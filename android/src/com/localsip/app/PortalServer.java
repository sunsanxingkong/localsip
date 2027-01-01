package com.localsip.app;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Captive-portal HTTP server on port 80. Any request (including the
 * Android/iOS connectivity checks) gets a 302 to the HTTPS call page,
 * which makes the guest phone pop the "sign in to network" portal.
 */
final class PortalServer {
    interface Listener { void onLog(String line); }

    private final Listener listener;
    volatile String targetUrl = "";
    /** silent: connectivity checks pass (204), no portal pop-up.
     *  ringing: checks get the portal page, phone pops sign-in. */
    volatile boolean silent = true;
    private ServerSocket serverSocket;
    private volatile boolean running;
    volatile int boundPort = 0;

    PortalServer(Listener listener) {
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        new Thread(() -> {
            try {
                try {
                    serverSocket = new ServerSocket();
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new java.net.InetSocketAddress(80));
                    boundPort = 80;
                } catch (Exception bind80) {
                    listener.onLog("80端口绑定被拒(" + bind80
                            + ")，改用8080短链接");
                    serverSocket = new ServerSocket();
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new java.net.InetSocketAddress(8080));
                    boundPort = 8080;
                }
                listener.onLog("门户服务已开 " + boundPort
                        + " 端口，目标 " + targetUrl);
                while (running) {
                    Socket client = serverSocket.accept();
                    new Thread(() -> handle(client)).start();
                }
            } catch (Exception e) {
                if (running) listener.onLog("门户服务启动失败: " + e);
                running = false;
            } finally {
                try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
            }
        }, "portal-server").start();
    }

    void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {}
    }

    boolean isRunning() { return running; }

    private void handle(Socket client) {
        try {
            client.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(client.getInputStream(),
                            StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                // drain headers
            }
            String target = targetUrl;
            boolean isCheck = requestLine != null
                    && (requestLine.contains("generate_204")
                    || requestLine.contains("hotspot-detect")
                    || requestLine.contains("connectivitycheck")
                    || requestLine.contains("ncsi.txt")
                    || requestLine.contains("success.txt"));
            if (silent && isCheck) {
                OutputStream out0 = client.getOutputStream();
                String resp;
                if (requestLine.contains("hotspot-detect")
                        || requestLine.contains("success.txt")) {
                    String ok = "<HTML><HEAD><TITLE>Success</TITLE></HEAD>"
                            + "<BODY>Success</BODY></HTML>";
                    resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n"
                            + "Content-Length: " + ok.length()
                            + "\r\nConnection: close\r\n\r\n" + ok;
                } else {
                    resp = "HTTP/1.1 204 No Content\r\n"
                            + "Content-Length: 0\r\n"
                            + "Connection: close\r\n\r\n";
                }
                out0.write(resp.getBytes(StandardCharsets.UTF_8));
                out0.flush();
                return;
            }
            String body = "<!DOCTYPE html><html><head><meta charset=utf-8>"
                    + "<meta name=viewport content='width=device-width,"
                    + "initial-scale=1'><title>LocalSIP 通话</title></head>"
                    + "<body style='font:16px/1.6 system-ui;color:#172032;background:#f5f5f5;"
                    + "padding:24px 12px'><main style='max-width:460px;margin:auto'>"
                    + "<h1>LocalSIP</h1><div style='padding:20px;border-radius:22px;background:white'>"
                    + "<h2 style='margin:0'>网页通话</h2><p>连接此热点即可通话，无需安装 App。</p>"
                    + "<a href='" + target + "' style='display:inline-block;"
                    + "background:#276ff1;color:white;font-size:18px;width:100%;text-align:center;"
                    + "padding:12px 0;border-radius:16px;text-decoration:none'>进入通话</a>"
                    + "<p style='color:#626d80'>请核对主机地址。若弹窗中无法使用麦克风或摄像头，"
                    + "请复制链接到系统浏览器打开。</p><div style='overflow-wrap:anywhere'>"
                    + target + "</div></div></main></body></html>";
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            OutputStream out = client.getOutputStream();
            // Connectivity-check paths must NOT return 204, otherwise the
            // phone thinks internet works and no portal pops up.
            String head = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/html; charset=utf-8\r\n"
                    + "Content-Length: " + bodyBytes.length + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(bodyBytes);
            out.flush();
            listener.onLog("门户访问: " + client.getInetAddress()
                    .getHostAddress() + " " + requestLine);
        } catch (Exception ignored) {
        } finally {
            try { client.close(); } catch (Exception ignored) {}
        }
    }
}
