package com.localsip.app;

import android.content.Context;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal SIP user agent (UDP): REGISTER with digest auth, INVITE/ACK/BYE/
 * CANCEL/INFO, PCMU audio via {@link RtpAudio}. Talks to the bundled
 * LocalSIP server and to standard servers/clients (e.g. Linphone peers).
 */
final class SipEngine {
    interface Listener {
        void onRegistration(boolean registered, String detail);
        void onIncomingCall(String fromExt);
        void onCallState(String state, String detail);
        void onLog(String line);
    }

    enum CallState { IDLE, CALLING, RINGING_IN, IN_CALL }

    private final Context context;
    private final Listener listener;
    private final Random random = new Random();
    private final ScheduledExecutorService timers =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sip-timers");
                t.setDaemon(true);
                return t;
            });

    private String serverHost = "";
    private int serverPort = 5060;
    private String ext = "";
    private String password = "";
    private InetAddress serverAddr;
    private DatagramSocket socket;
    private String localIp = "127.0.0.1";
    private int localPort;
    private volatile boolean running;
    private volatile boolean registered;
    private int cseqCounter = random.nextInt(10000);
    private String registerCallId;
    private String cachedChallenge; // last WWW-Authenticate value
    private int authNc;

    // current call
    private volatile CallState callState = CallState.IDLE;
    private String callId;
    private String remoteExt = "";
    private String remoteTag = "";
    private String localTag = "";
    private String remoteContactUri = "";
    private int inviteCseq;
    private String inviteBranch = "";
    private boolean iAmCaller;
    private int dialGeneration;
    private DatagramSocket rtpSocket;
    private RtpAudio rtpAudio;
    private RtpAudio.PcmSink bridgeSink;
    private java.util.concurrent.BlockingQueue<byte[]> bridgeSource;

    /** Route call audio to/from an external PCM bridge (web guest). */
    synchronized void setMediaBridge(RtpAudio.PcmSink sink,
            java.util.concurrent.BlockingQueue<byte[]> source) {
        bridgeSink = sink;
        bridgeSource = source;
        if (rtpAudio != null) rtpAudio.setBridge(sink, source);
    }

    synchronized void clearMediaBridge() {
        bridgeSink = null;
        bridgeSource = null;
        if (rtpAudio != null) rtpAudio.setBridge(null, null);
    }
    private SipMessage incomingInvite;
    // where signalling for the current call goes: the server, or the peer
    // phone itself in LAN direct mode
    private InetAddress callDestAddr;
    private int callDestPort = 5060;
    private InetAddress incomingAddr;
    private int incomingPort = 5060;
    private boolean directCall;
    private String peerHost = "";
    private volatile boolean ackReceived;
    private byte[] lastOkBytes;
    private String byeKey;
    private volatile boolean byeAcked;

    // retransmission of the last unanswered request
    private byte[] pendingBytes;
    private String pendingKey; // cseq + method
    private int pendingTries;
    private InetAddress pendingAddr;
    private int pendingPort = 5060;

    SipEngine(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        timers.scheduleWithFixedDelay(this::retransmitTick, 1, 1, TimeUnit.SECONDS);
    }

    CallState callState() { return callState; }
    boolean isRegistered() { return registered; }
    String remoteExt() { return remoteExt; }
    int localPort() { return localPort; }

    /** Listen for direct LAN calls without registering to a server. */
    synchronized void startListening(String myExt) {
        if (myExt != null && !myExt.isEmpty()) this.ext = myExt;
        new Thread(() -> {
            try {
                ensureSocket();
                listener.onLog("局域网直连监听中，分机 " + ext
                        + "（" + localIp + ":" + localPort + "）");
            } catch (Exception e) {
                listener.onLog("监听启动失败: " + e.getMessage());
            }
        }, "sip-listen").start();
    }

    private String fromHost() { return directCall ? localIp : serverHost; }
    private String toHost() { return directCall ? peerHost : serverHost; }

    String peerIp() {
        if (!directCall) return null; // The SIP proxy is not a video peer.
        if (callDestAddr != null) return callDestAddr.getHostAddress();
        return peerHost;
    }

    void setMuted(boolean muted) {
        if (rtpAudio != null) rtpAudio.setMuted(muted);
    }

    // ---------------- configuration / registration ----------------

    synchronized void configureAndRegister(String host, int port, String ext, String password) {
        directCall = false;
        boolean changed = !host.equals(serverHost) || port != serverPort
                || !ext.equals(this.ext) || !password.equals(this.password);
        this.serverHost = host;
        this.serverPort = port;
        this.ext = ext;
        this.password = password;
        if (changed) {
            hangupInternal(false);
            closeSocket();
            cachedChallenge = null;
            registered = false;
            registerCallId = null;
        }
        new Thread(() -> {
            try {
                ensureSocket();
                sendRegister(300);
            } catch (Exception e) {
                listener.onRegistration(false, "无法连接服务器: " + e.getMessage());
                listener.onLog("register error: " + e);
            }
        }, "sip-register").start();
    }

    synchronized void unregister() {
        if (socket == null) return;
        new Thread(() -> {
            try {
                sendRegister(0);
            } catch (Exception ignored) {}
            registered = false;
            listener.onRegistration(false, "已注销");
        }, "sip-unregister").start();
    }

    private synchronized void ensureSocket() throws Exception {
        if (socket != null && !socket.isClosed()) return;
        if (serverHost != null && !serverHost.isEmpty()) {
            serverAddr = InetAddress.getByName(serverHost);
        }
        try {
            socket = new DatagramSocket(5060);
        } catch (Exception e) {
            socket = new DatagramSocket(); // 5060 taken: ephemeral is fine
        }
        localPort = socket.getLocalPort();
        localIp = discoverLocalIp();
        running = true;
        Thread rx = new Thread(this::receiveLoop, "sip-rx");
        rx.setDaemon(true);
        rx.start();
        listener.onLog("本地 " + localIp + ":" + localPort
                + (serverAddr != null
                        ? " -> 服务器 " + serverAddr.getHostAddress() + ":" + serverPort
                        : ""));
    }

    private String discoverLocalIp() {
        String lan = interfaceIp();
        if (!lan.equals("127.0.0.1")) return lan;
        if (serverAddr == null) return lan;
        try {
            DatagramSocket probe = new DatagramSocket();
            probe.connect(serverAddr, serverPort);
            String ip = probe.getLocalAddress().getHostAddress();
            probe.close();
            if (ip != null && !ip.equals("0.0.0.0")) return ip;
        } catch (Exception ignored) {}
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface ni : Collections.list(ifaces)) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String ip = a.getHostAddress();
                    if (ip != null && ip.indexOf(':') < 0) return ip;
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }

    /** Best LAN address: prefer Wi-Fi/Ethernet, skip VPN tunnels (tun0 etc.)
     *  and mobile data interfaces, which peers on the LAN cannot reach. */
    private String interfaceIp() {
        String best = null;
        int bestScore = -1;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface ni : Collections.list(ifaces)) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName().toLowerCase(Locale.US);
                if (name.startsWith("tun") || name.startsWith("ppp")
                        || name.startsWith("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("ipsec") || name.startsWith("wg")) {
                    continue;
                }
                int score = 0;
                if (name.startsWith("wlan") || name.startsWith("ap")
                        || name.startsWith("swlan") || name.startsWith("eth")
                        || name.startsWith("en")) score += 100;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String ip = a.getHostAddress();
                    if (ip == null || ip.indexOf(':') >= 0
                            || ip.startsWith("169.254.")) continue;
                    int s2 = score;
                    if (ip.startsWith("192.168.")) s2 += 50;
                    else if (ip.startsWith("10.")) s2 += 40;
                    else if (ip.startsWith("172.")) s2 += 30;
                    if (s2 > bestScore) {
                        bestScore = s2;
                        best = ip;
                    }
                }
            }
        } catch (Exception ignored) {}
        return best != null ? best : "127.0.0.1";
    }

    private synchronized void closeSocket() {
        running = false;
        if (socket != null) socket.close();
        socket = null;
    }

    private void sendRegister(int expires) {
        if (registerCallId == null) registerCallId = randomHex(12) + "@" + localIp;
        String uri = "sip:" + serverHost;
        List<String> extra = new ArrayList<>();
        extra.add("Expires: " + expires);
        if (cachedChallenge != null) {
            extra.add(authorizationHeader("REGISTER", uri, cachedChallenge, false));
        }
        String text = buildRequest("REGISTER", uri, registerCallId,
                "<sip:" + ext + "@" + serverHost + ">", nextCseq(), null, extra, "");
        sendTracked(text, "REGISTER", serverAddr, serverPort);
        listener.onLog("REGISTER " + ext + " (expires=" + expires + ")");
    }

    // ---------------- outgoing call ----------------

    synchronized void call(String targetExt) {
        if (callState != CallState.IDLE) {
            listener.onLog("已有通话进行中");
            return;
        }
        final int attempt = ++dialGeneration;
        callState = CallState.CALLING;
        new Thread(() -> {
            try {
                ensureSocket();
                synchronized (SipEngine.this) {
                    if (attempt != dialGeneration) return;
                    directCall = false;
                    callDestAddr = serverAddr;
                    callDestPort = serverPort;
                    remoteExt = targetExt;
                    callId = randomHex(12) + "@" + localIp;
                    localTag = randomHex(8);
                    remoteTag = "";
                    remoteContactUri = "";
                    iAmCaller = true;
                    inviteCseq = nextCseq();
                    inviteBranch = "z9hG4bK" + randomHex(10);
                    rtpSocket = new DatagramSocket();
                    sendInvite(null);
                    listener.onCallState("CALLING", "正在呼叫 " + targetExt + " …");
                }
                final String timeoutCallId = callId;
                timers.schedule(() -> {
                    if (callState == CallState.CALLING
                            && timeoutCallId != null
                            && timeoutCallId.equals(callId)) {
                        listener.onLog("呼叫超时");
                        hangup();
                    }
                }, 60, TimeUnit.SECONDS);
            } catch (Exception e) {
                synchronized (SipEngine.this) {
                    if (attempt != dialGeneration) return;
                    resetCall();
                    listener.onCallState("IDLE", "呼叫失败: " + e.getMessage());
                }
            }
        }, "sip-call").start();
    }

    /** Call a phone found on the LAN directly, no server involved. */
    synchronized void callDirect(String peerIp, int peerPort, String targetExt,
                                 String myExt) {
        if (callState != CallState.IDLE) {
            listener.onLog("已有通话进行中");
            return;
        }
        if (myExt != null && !myExt.isEmpty()) this.ext = myExt;
        final int attempt = ++dialGeneration;
        callState = CallState.CALLING;
        new Thread(() -> {
            try {
                ensureSocket();
                synchronized (SipEngine.this) {
                    if (attempt != dialGeneration) return;
                    directCall = true;
                    peerHost = peerIp;
                    callDestAddr = InetAddress.getByName(peerIp);
                    callDestPort = peerPort;
                    localIp = interfaceIp();
                    remoteExt = targetExt;
                    callId = randomHex(12) + "@" + localIp;
                    localTag = randomHex(8);
                    remoteTag = "";
                    remoteContactUri = "";
                    iAmCaller = true;
                    inviteCseq = nextCseq();
                    inviteBranch = "z9hG4bK" + randomHex(10);
                    rtpSocket = new DatagramSocket();
                    sendInvite(null);
                    listener.onCallState("CALLING", "等待对方接听…");
                }
                final String timeoutCallId = callId;
                timers.schedule(() -> {
                    if (callState == CallState.CALLING
                            && timeoutCallId != null
                            && timeoutCallId.equals(callId)) {
                        listener.onLog("呼叫超时");
                        hangup();
                    }
                }, 60, TimeUnit.SECONDS);
            } catch (Exception e) {
                synchronized (SipEngine.this) {
                    if (attempt != dialGeneration) return;
                    resetCall();
                    listener.onCallState("IDLE", "直连呼叫失败: " + e.getMessage());
                }
            }
        }, "sip-call-direct").start();
    }

    private void sendInvite(String proxyChallenge) {
        String uri = directCall
                ? "sip:" + remoteExt + "@" + peerHost + ":" + callDestPort
                : "sip:" + remoteExt + "@" + serverHost;
        List<String> extra = new ArrayList<>();
        extra.add("Allow: INVITE, ACK, BYE, CANCEL, OPTIONS, INFO, MESSAGE");
        if (proxyChallenge != null) {
            extra.add(authorizationHeader("INVITE", uri, proxyChallenge, true));
        }
        String text = buildRequest("INVITE", uri, callId,
                "<sip:" + remoteExt + "@" + toHost() + ">",
                inviteCseq, inviteBranch, extra, sdpOffer());
        sendTracked(text, "INVITE", callDestAddr, callDestPort);
        listener.onLog("INVITE -> " + remoteExt);
    }

    private String sdpOffer() {
        int port = rtpSocket != null ? rtpSocket.getLocalPort() : 40000;
        return "v=0\r\n"
                + "o=" + ext + " " + (System.currentTimeMillis() / 1000) + " 1 IN IP4 " + localIp + "\r\n"
                + "s=LocalSIP\r\n"
                + "c=IN IP4 " + localIp + "\r\n"
                + "t=0 0\r\n"
                + "m=audio " + port + " RTP/AVP 0 8 101\r\n"
                + "a=rtpmap:0 PCMU/8000\r\n"
                + "a=rtpmap:8 PCMA/8000\r\n"
                + "a=rtpmap:101 telephone-event/8000\r\n"
                + "a=fmtp:101 0-16\r\n"
                + "a=sendrecv\r\n";
    }

    // ---------------- answer / hangup ----------------

    synchronized void answer() {
        if (callState != CallState.RINGING_IN || incomingInvite == null) return;
        try {
            rtpSocket = new DatagramSocket();
            List<String> extra = new ArrayList<>();
            extra.add("Contact: <sip:" + ext + "@" + localIp + ":" + localPort + ">");
            extra.add("Allow: INVITE, ACK, BYE, CANCEL, OPTIONS, INFO, MESSAGE");
            String text = buildResponse(incomingInvite, 200, extra, sdpOffer());
            sendRaw(text, incomingAddr, incomingPort);
            lastOkBytes = text.getBytes(StandardCharsets.UTF_8);
            ackReceived = false;
            final String okCallId = callId;
            final InetAddress okAddr = incomingAddr;
            final int okPort = incomingPort;
            timers.scheduleWithFixedDelay(() -> {
                if (ackReceived || callState != CallState.IN_CALL
                        || okCallId == null || !okCallId.equals(callId)
                        || lastOkBytes == null) {
                    return;
                }
                try {
                    DatagramSocket sock = socket;
                    if (sock != null && okAddr != null) {
                        sock.send(new DatagramPacket(lastOkBytes,
                                lastOkBytes.length, okAddr, okPort));
                    }
                } catch (Exception ignored) {}
            }, 700, 700, TimeUnit.MILLISECONDS);
            listener.onLog("已接听，200 OK 已发（未确认前会重发）");
            callState = CallState.IN_CALL;
            startAudioFromSdp(incomingInvite.body);
            listener.onCallState("IN_CALL", "通话中 " + remoteExt);
        } catch (Exception e) {
            listener.onLog("接听失败: " + e);
            hangup();
        }
    }

    synchronized void reject() {
        if (callState == CallState.RINGING_IN && incomingInvite != null) {
            sendRaw(buildResponse(incomingInvite, 603, null, ""),
                    incomingAddr, incomingPort);
        }
        resetCall();
        listener.onCallState("IDLE", "已拒绝来电");
    }

    synchronized void hangup() {
        hangupInternal(true);
    }

    /** Resend BYE/CANCEL a few times until the peer confirms with 200. */
    private void scheduleHangupRetransmit(String text, InetAddress addr, int port) {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("(?m)^CSeq: (.+)$").matcher(text);
        byeKey = m.find() ? m.group(1).trim() : null;
        byeAcked = false;
        final String key = byeKey;
        long[] delays = {500, 1000, 2000, 4000};
        for (long delay : delays) {
            timers.schedule(() -> {
                if (byeAcked || key == null || !key.equals(byeKey)) return;
                try {
                    DatagramSocket sock = socket;
                    if (sock != null && addr != null) {
                        sock.send(new DatagramPacket(bytes, bytes.length, addr, port));
                    }
                } catch (Exception ignored) {}
            }, delay, TimeUnit.MILLISECONDS);
        }
    }

    private synchronized void hangupInternal(boolean notify) {
        try {
            if (callState == CallState.CALLING && callId != null) {
                // CANCEL reuses the INVITE branch and CSeq (RFC 3261 9.1)
                String uri = directCall
                        ? "sip:" + remoteExt + "@" + peerHost + ":" + callDestPort
                        : "sip:" + remoteExt + "@" + serverHost;
                String text = buildRequest("CANCEL", uri, callId,
                        "<sip:" + remoteExt + "@" + toHost() + ">"
                                + (remoteTag.isEmpty() ? "" : ";tag=" + remoteTag),
                        inviteCseq, inviteBranch, null, "");
                sendTracked(text, "CANCEL", callDestAddr, callDestPort);
                scheduleHangupRetransmit(text, callDestAddr, callDestPort);
            } else if (callState == CallState.IN_CALL) {
                String uri = remoteContactUri.isEmpty()
                        ? "sip:" + remoteExt + "@" + toHost() : remoteContactUri;
                String to = "<sip:" + remoteExt + "@" + toHost() + ">"
                        + (remoteTag.isEmpty() ? "" : ";tag=" + remoteTag);
                // when we were the callee, From/To swap roles
                String text;
                if (iAmCaller) {
                    text = buildRequest("BYE", uri, callId, to, nextCseq(), null, null, "");
                } else {
                    text = buildRequestAsCallee("BYE", uri, nextCseq());
                }
                sendTracked(text, "BYE", callDestAddr, callDestPort);
                scheduleHangupRetransmit(text, callDestAddr, callDestPort);
            } else if (callState == CallState.RINGING_IN) {
                reject();
                return;
            }
        } catch (Exception e) {
            listener.onLog("hangup error: " + e);
        }
        resetCall();
        if (notify) listener.onCallState("IDLE", "通话结束");
    }

    synchronized void sendDtmf(char digit) {
        if (callState != CallState.IN_CALL) return;
        String uri = remoteContactUri.isEmpty()
                ? "sip:" + remoteExt + "@" + toHost() : remoteContactUri;
        List<String> extra = new ArrayList<>();
        extra.add("Content-Type: application/dtmf-relay");
        String body = "Signal=" + digit + "\r\nDuration=160\r\n";
        String text;
        if (iAmCaller) {
            String to = "<sip:" + remoteExt + "@" + toHost() + ">"
                    + (remoteTag.isEmpty() ? "" : ";tag=" + remoteTag);
            text = buildRequest("INFO", uri, callId, to, nextCseq(), null, extra, body);
        } else {
            text = buildRequestAsCallee("INFO", uri, nextCseq(), extra, body);
        }
        sendRaw(text, callDestAddr, callDestPort);
    }

    private synchronized void resetCall() {
        dialGeneration++;
        callId = null;
        callState = CallState.IDLE;
        incomingInvite = null;
        directCall = false;
        peerHost = "";
        ackReceived = false;
        lastOkBytes = null;
        if (rtpAudio != null) {
            rtpAudio.stop();
            rtpAudio = null;
        }
        if (rtpSocket != null) {
            rtpSocket.close();
            rtpSocket = null;
        }
        pendingBytes = null;
        pendingKey = null;
    }

    private void startAudioFromSdp(String sdp) {
        String ip = null;
        int port = -1;
        for (String line : sdp.split("\r?\n")) {
            if (line.startsWith("c=IN IP4 ")) ip = line.substring(9).trim();
            if (line.startsWith("m=audio ")) {
                String[] parts = line.split(" ");
                if (parts.length > 1) {
                    try { port = Integer.parseInt(parts[1]); } catch (Exception ignored) {}
                }
            }
        }
        if (ip == null || port <= 0 || rtpSocket == null) {
            listener.onLog("对方 SDP 无音频地址");
            return;
        }
        try {
            rtpAudio = new RtpAudio(context, rtpSocket, ip, port);
            if (bridgeSink != null || bridgeSource != null) {
                rtpAudio.setBridge(bridgeSink, bridgeSource);
            }
            rtpAudio.start();
            listener.onLog("音频 -> " + ip + ":" + port);
            final String watchCallId = callId;
            final RtpAudio watchAudio = rtpAudio;
            final long startedAt = System.currentTimeMillis();
            timers.scheduleWithFixedDelay(() -> {
                if (callState != CallState.IN_CALL
                        || watchCallId == null || !watchCallId.equals(callId)
                        || rtpAudio != watchAudio) {
                    return;
                }
                long now = System.currentTimeMillis();
                long last = watchAudio.lastPacketAt();
                if (now - startedAt > 12000 && last > 0 && now - last > 10000) {
                    listener.onLog("对方音频中断，判定已挂断");
                    synchronized (SipEngine.this) {
                        resetCall();
                    }
                    listener.onCallState("IDLE", "对方已挂断");
                }
            }, 3, 3, TimeUnit.SECONDS);
        } catch (Exception e) {
            listener.onLog("音频启动失败: " + e);
        }
    }

    // ---------------- receiving ----------------

    private void receiveLoop() {
        byte[] buf = new byte[65535];
        while (running && socket != null && !socket.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(packet);
            } catch (Exception e) {
                if (running) listener.onLog("recv error: " + e.getMessage());
                break;
            }
            String text = new String(packet.getData(), 0, packet.getLength(),
                    StandardCharsets.UTF_8);
            try {
                handle(SipMessage.parse(text),
                        packet.getAddress(), packet.getPort());
            } catch (Exception e) {
                listener.onLog("parse error: " + e);
            }
        }
    }

    private synchronized void handle(SipMessage msg, InetAddress fromAddr,
                                     int fromPort) {
        if (msg == null) return;
        if (msg.isResponse) {
            handleResponse(msg);
        } else {
            handleRequest(msg, fromAddr, fromPort);
        }
    }

    private void handleResponse(SipMessage msg) {
        String cseq = msg.header("cseq");
        String method = cseq.contains(" ") ? cseq.split(" ")[1] : "";
        if ((method.equals("BYE") || method.equals("CANCEL"))
                && cseq.equals(byeKey)) {
            byeAcked = true;
            listener.onLog("对方已确认挂断");
        }
        listener.onLog("<- " + msg.status + " " + msg.reason + " (" + method + ")");
        if ("INVITE".equals(method) && (!iAmCaller || !msg.header("call-id").equals(callId)
                || !cseq.equals(inviteCseq + " INVITE") || callState != CallState.CALLING)) return;
        if (pendingKey != null && pendingKey.equals(cseq)) {
            if (msg.status >= 200) {
                pendingBytes = null;
                pendingKey = null;
            }
        }
        switch (method) {
            case "REGISTER":
                if (msg.status == 401 || msg.status == 407) {
                    String challenge = msg.header("www-authenticate");
                    if (challenge.isEmpty()) challenge = msg.header("proxy-authenticate");
                    if (!challenge.isEmpty() && !challenge.equals(cachedChallenge)) {
                        cachedChallenge = challenge;
                        sendRegister(300);
                    } else if (!challenge.isEmpty()) {
                        // same challenge again: password likely wrong
                        cachedChallenge = challenge;
                        registered = false;
                        listener.onRegistration(false, "注册被拒: 密码错误?");
                    }
                } else if (msg.status == 200) {
                    boolean was = registered;
                    registered = true;
                    listener.onRegistration(true, "已注册 " + ext + " @ " + serverHost);
                    if (!was) scheduleRefresh();
                } else if (msg.status >= 400) {
                    registered = false;
                    listener.onRegistration(false, "注册失败 " + msg.status + " " + msg.reason);
                }
                break;
            case "INVITE":
                if (msg.status == 401 || msg.status == 407) {
                    String challenge = msg.header("proxy-authenticate");
                    if (challenge.isEmpty()) challenge = msg.header("www-authenticate");
                    inviteCseq = nextCseq();
                    inviteBranch = "z9hG4bK" + randomHex(10);
                    sendInvite(challenge);
                } else if (msg.status == 180 || msg.status == 183) {
                    remoteTag = tagOf(msg.header("to"));
                    listener.onCallState("CALLING", "对方振铃中 …");
                } else if (msg.status == 200) {
                    if (callState == CallState.CALLING) {
                        remoteTag = tagOf(msg.header("to"));
                        remoteContactUri = contactUri(msg.header("contact"));
                        // ACK for 2xx: new branch, same CSeq number
                        String uri = remoteContactUri.isEmpty()
                                ? "sip:" + remoteExt + "@" + toHost() : remoteContactUri;
                        String to = "<sip:" + remoteExt + "@" + toHost() + ">"
                                + (remoteTag.isEmpty() ? "" : ";tag=" + remoteTag);
                        sendRaw(buildRequest("ACK", uri, callId, to,
                                inviteCseq, null, null, ""),
                                callDestAddr, callDestPort);
                        callState = CallState.IN_CALL;
                        startAudioFromSdp(msg.body);
                        listener.onCallState("IN_CALL", "通话中 " + remoteExt);
                    }
                } else if (msg.status >= 300) {
                    // ACK the error response, then end
                    String uri = directCall
                            ? "sip:" + remoteExt + "@" + peerHost + ":" + callDestPort
                            : "sip:" + remoteExt + "@" + serverHost;
                    String to = "<sip:" + remoteExt + "@" + toHost() + ">"
                            + (tagOf(msg.header("to")).isEmpty()
                            ? "" : ";tag=" + tagOf(msg.header("to")));
                    sendRaw(buildRequest("ACK", uri, callId, to,
                            inviteCseq, inviteBranch, null, ""),
                            callDestAddr, callDestPort);
                    String detail = msg.status == 486 ? "对方忙"
                            : msg.status == 480 ? "对方不在线"
                            : msg.status == 603 ? "对方拒绝"
                            : "呼叫失败 " + msg.status + " " + msg.reason;
                    resetCall();
                    listener.onCallState("IDLE", detail);
                }
                break;
            default:
                break;
        }
    }

    private void handleRequest(SipMessage msg, InetAddress fromAddr, int fromPort) {
        listener.onLog("<- " + msg.method + " from " + userOf(msg.header("from")));
        switch (msg.method) {
            case "INVITE": {
                if (callState != CallState.IDLE
                        && msg.header("call-id").equals(callId)
                        && incomingInvite != null) {
                    // retransmitted INVITE: repeat our last response
                    if (callState == CallState.RINGING_IN) {
                        sendRaw(buildResponse(incomingInvite, 180, null, ""),
                                fromAddr, fromPort);
                    } else if (callState == CallState.IN_CALL && !iAmCaller) {
                        List<String> extra = new ArrayList<>();
                        extra.add("Contact: <sip:" + ext + "@" + localIp
                                + ":" + localPort + ">");
                        sendRaw(buildResponse(incomingInvite, 200, extra, sdpOffer()),
                                fromAddr, fromPort);
                    }
                    return;
                }
                if (callState != CallState.IDLE) {
                    sendRaw(buildResponse(msg, 486, null, ""), fromAddr, fromPort);
                    return;
                }
                incomingInvite = msg;
                incomingAddr = fromAddr;
                incomingPort = fromPort;
                callDestAddr = fromAddr;
                callDestPort = fromPort;
                // a call that did not come through our server is a direct call
                directCall = !registered || serverAddr == null
                        || !fromAddr.equals(serverAddr);
                peerHost = fromAddr.getHostAddress();
                if (directCall) localIp = interfaceIp();
                callId = msg.header("call-id");
                remoteExt = userOf(msg.header("from"));
                remoteTag = tagOf(msg.header("from"));
                localTag = randomHex(8);
                remoteContactUri = contactUri(msg.header("contact"));
                iAmCaller = false;
                callState = CallState.RINGING_IN;
                sendRaw(buildResponse(msg, 180, null, ""), fromAddr, fromPort);
                listener.onIncomingCall(remoteExt);
                break;
            }
            case "ACK":
                if (!msg.header("call-id").equals(callId)) return;
                ackReceived = true;
                lastOkBytes = null;
                listener.onLog("收到 ACK，通话确认");
                break;
            case "BYE":
                sendRaw(buildResponse(msg, 200, null, ""), fromAddr, fromPort);
                if (!msg.header("call-id").equals(callId)) return;
                resetCall();
                listener.onCallState("IDLE", "对方已挂断");
                break;
            case "CANCEL":
                sendRaw(buildResponse(msg, 200, null, ""), fromAddr, fromPort);
                if (!msg.header("call-id").equals(callId) || callState != CallState.RINGING_IN) return;
                if (incomingInvite != null) {
                    sendRaw(buildResponse(incomingInvite, 487, null, ""),
                            fromAddr, fromPort);
                }
                resetCall();
                listener.onCallState("IDLE", "对方已取消呼叫");
                break;
            case "INFO":
                sendRaw(buildResponse(msg, 200, null, ""), fromAddr, fromPort);
                listener.onLog("DTMF: " + msg.body.trim().replace("\r\n", " "));
                break;
            case "MESSAGE":
                sendRaw(buildResponse(msg, 200, null, ""), fromAddr, fromPort);
                listener.onLog("消息 " + userOf(msg.header("from")) + ": " + msg.body.trim());
                break;
            case "OPTIONS":
                sendRaw(buildResponse(msg, 200,
                        Collections.singletonList(
                                "Allow: INVITE, ACK, BYE, CANCEL, OPTIONS, INFO, MESSAGE"), ""),
                        fromAddr, fromPort);
                break;
            default:
                sendRaw(buildResponse(msg, 400, null, ""), fromAddr, fromPort);
                break;
        }
    }

    private void scheduleRefresh() {
        timers.schedule(() -> {
            if (registered && socket != null) {
                try { sendRegister(300); } catch (Exception ignored) {}
                scheduleRefresh();
            }
        }, 240, TimeUnit.SECONDS);
    }

    // ---------------- message building ----------------

    private synchronized int nextCseq() {
        return ++cseqCounter;
    }

    private String buildRequest(String method, String uri, String callIdValue,
                                String to, int cseq, String branch,
                                List<String> extra, String body) {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(uri).append(" SIP/2.0\r\n");
        sb.append("Via: SIP/2.0/UDP ").append(localIp).append(':').append(localPort)
                .append(";branch=")
                .append(branch != null ? branch : "z9hG4bK" + randomHex(10))
                .append(";rport\r\n");
        sb.append("Max-Forwards: 70\r\n");
        sb.append("From: <sip:").append(ext).append('@').append(fromHost())
                .append(">;tag=").append(localTag.isEmpty() ? randomHex(8) : localTag)
                .append("\r\n");
        sb.append("To: ").append(to).append("\r\n");
        sb.append("Call-ID: ").append(callIdValue).append("\r\n");
        sb.append("CSeq: ").append(cseq).append(' ').append(method).append("\r\n");
        sb.append("Contact: <sip:").append(ext).append('@').append(localIp)
                .append(':').append(localPort).append(">\r\n");
        sb.append("User-Agent: LocalSIP/1.0\r\n");
        if (extra != null) {
            for (String h : extra) sb.append(h).append("\r\n");
        }
        if (body != null && !body.isEmpty()
                && (extra == null || extra.stream().noneMatch(
                        h -> h.toLowerCase(Locale.US).startsWith("content-type")))) {
            sb.append("Content-Type: application/sdp\r\n");
        }
        sb.append("Content-Length: ")
                .append(body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length)
                .append("\r\n\r\n");
        if (body != null) sb.append(body);
        return sb.toString();
    }

    /** Request inside a dialog where the peer called us: From/To are swapped. */
    private String buildRequestAsCallee(String method, String uri, int cseq) {
        return buildRequestAsCallee(method, uri, cseq, null, "");
    }

    private String buildRequestAsCallee(String method, String uri, int cseq,
                                        List<String> extra, String body) {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(uri).append(" SIP/2.0\r\n");
        sb.append("Via: SIP/2.0/UDP ").append(localIp).append(':').append(localPort)
                .append(";branch=z9hG4bK").append(randomHex(10)).append(";rport\r\n");
        sb.append("Max-Forwards: 70\r\n");
        sb.append("From: <sip:").append(ext).append('@').append(fromHost())
                .append(">;tag=").append(localTag).append("\r\n");
        sb.append("To: <sip:").append(remoteExt).append('@').append(toHost())
                .append(">;tag=").append(remoteTag).append("\r\n");
        sb.append("Call-ID: ").append(callId).append("\r\n");
        sb.append("CSeq: ").append(cseq).append(' ').append(method).append("\r\n");
        sb.append("Contact: <sip:").append(ext).append('@').append(localIp)
                .append(':').append(localPort).append(">\r\n");
        if (extra != null) {
            for (String h : extra) sb.append(h).append("\r\n");
        }
        sb.append("Content-Length: ")
                .append(body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length)
                .append("\r\n\r\n");
        if (body != null) sb.append(body);
        return sb.toString();
    }

    private String buildResponse(SipMessage req, int status,
                                 List<String> extra, String body) {
        String reason;
        switch (status) {
            case 180: reason = "Ringing"; break;
            case 200: reason = "OK"; break;
            case 486: reason = "Busy Here"; break;
            case 487: reason = "Request Terminated"; break;
            case 603: reason = "Decline"; break;
            default: reason = "Response"; break;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("SIP/2.0 ").append(status).append(' ').append(reason).append("\r\n");
        for (String via : req.headersAll("via")) {
            sb.append("Via: ").append(via).append("\r\n");
        }
        sb.append("From: ").append(req.header("from")).append("\r\n");
        String to = req.header("to");
        if (!to.contains(";tag=")) to = to + ";tag=" + localTag;
        sb.append("To: ").append(to).append("\r\n");
        sb.append("Call-ID: ").append(req.header("call-id")).append("\r\n");
        sb.append("CSeq: ").append(req.header("cseq")).append("\r\n");
        if (extra != null) {
            for (String h : extra) sb.append(h).append("\r\n");
        }
        if (body != null && !body.isEmpty()) {
            sb.append("Content-Type: application/sdp\r\n");
        }
        sb.append("Content-Length: ")
                .append(body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length)
                .append("\r\n\r\n");
        if (body != null) sb.append(body);
        return sb.toString();
    }

    private String authorizationHeader(String method, String uri,
                                       String challenge, boolean proxy) {
        Map<String, String> d = parseDigestParams(challenge);
        String realm = d.getOrDefault("realm", "");
        String nonce = d.getOrDefault("nonce", "");
        String qop = d.get("qop");
        String ha1 = md5(ext + ":" + realm + ":" + password);
        String ha2 = md5(method + ":" + uri);
        StringBuilder sb = new StringBuilder(proxy ? "Proxy-Authorization" : "Authorization");
        sb.append(": Digest username=\"").append(ext)
                .append("\", realm=\"").append(realm)
                .append("\", nonce=\"").append(nonce)
                .append("\", uri=\"").append(uri).append('"');
        if (qop != null && qop.contains("auth")) {
            String nc = String.format(Locale.US, "%08x", ++authNc);
            String cnonce = randomHex(8);
            String response = md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce
                    + ":auth:" + ha2);
            sb.append(", response=\"").append(response)
                    .append("\", qop=auth, nc=").append(nc)
                    .append(", cnonce=\"").append(cnonce).append('"');
        } else {
            sb.append(", response=\"").append(md5(ha1 + ":" + nonce + ":" + ha2)).append('"');
        }
        sb.append(", algorithm=MD5");
        return sb.toString();
    }

    // ---------------- sending / retransmission ----------------

    private final java.util.concurrent.ExecutorService sendExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private void sendRaw(String text, InetAddress addr, int port) {
        // UI thread also sends (hangup); offload to avoid
        // NetworkOnMainThreadException, single thread keeps order.
        sendExecutor.execute(() -> doSendRaw(text, addr, port));
    }

    private void doSendRaw(String text, InetAddress addr, int port) {
        try {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            DatagramSocket s = socket;
            InetAddress target = addr != null ? addr : serverAddr;
            int targetPort = addr != null ? port : serverPort;
            if (s != null && target != null) {
                s.send(new DatagramPacket(bytes, bytes.length, target, targetPort));
            }
        } catch (Exception e) {
            listener.onLog("send error: " + e);
        }
    }

    private synchronized void sendTracked(String text, String method,
                                          InetAddress addr, int port) {
        sendRaw(text, addr, port);
        pendingAddr = addr;
        pendingPort = port;
        Matcher m = Pattern.compile("(?m)^CSeq: (.+)$").matcher(text);
        pendingKey = m.find() ? m.group(1).trim() : null;
        pendingBytes = text.getBytes(StandardCharsets.UTF_8);
        pendingTries = 0;
    }

    private void retransmitTick() {
        byte[] bytes;
        synchronized (this) {
            if (pendingBytes == null) return;
            boolean isInvite = pendingKey != null
                    && pendingKey.endsWith("INVITE");
            ++pendingTries;
            if (isInvite) {
                if (callState != CallState.CALLING || pendingTries > 90) {
                    pendingBytes = null;
                    pendingKey = null;
                    return;
                }
                if (pendingTries % 2 == 1) return; // resend every ~2s
            } else if (pendingTries > 6) {
                String key = pendingKey;
                pendingBytes = null;
                pendingKey = null;
                if (key != null && key.endsWith("REGISTER")) {
                    registered = false;
                    listener.onRegistration(false, "注册超时: 服务器无响应");
                }
                return;
            }
            bytes = pendingBytes;
        }
        try {
            DatagramSocket s = socket;
            InetAddress target = pendingAddr != null ? pendingAddr : serverAddr;
            int targetPort = pendingAddr != null ? pendingPort : serverPort;
            if (s != null && target != null) {
                s.send(new DatagramPacket(bytes, bytes.length, target, targetPort));
            }
        } catch (Exception ignored) {}
    }

    // ---------------- parsing helpers ----------------

    private static Map<String, String> parseDigestParams(String value) {
        Map<String, String> out = new HashMap<>();
        Matcher m = Pattern.compile("(\\w+)=\"([^\"]*)\"|(\\w+)=([^,\\s]+)").matcher(value);
        while (m.find()) {
            if (m.group(1) != null) out.put(m.group(1).toLowerCase(Locale.US), m.group(2));
            else out.put(m.group(3).toLowerCase(Locale.US), m.group(4));
        }
        return out;
    }

    private static String userOf(String headerValue) {
        Matcher m = Pattern.compile("sips?:([^@;>\\s]+)@").matcher(headerValue);
        return m.find() ? m.group(1) : "";
    }

    private static String tagOf(String headerValue) {
        Matcher m = Pattern.compile(";tag=([^;\\s>]+)").matcher(headerValue);
        return m.find() ? m.group(1) : "";
    }

    private static String contactUri(String contact) {
        Matcher m = Pattern.compile("<(sips?:[^>]+)>").matcher(contact);
        if (m.find()) return m.group(1);
        Matcher m2 = Pattern.compile("(sips?:[^;\\s]+)").matcher(contact);
        return m2.find() ? m2.group(1) : "";
    }

    private String randomHex(int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) sb.append(Integer.toHexString(random.nextInt(16)));
        return sb.toString();
    }

    private static String md5(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static final class SipMessage {
        boolean isResponse;
        int status;
        String reason = "";
        String method = "";
        String uri = "";
        String body = "";
        final Map<String, List<String>> headers = new HashMap<>();

        String header(String name) {
            List<String> v = headers.get(name);
            return (v == null || v.isEmpty()) ? "" : v.get(0);
        }

        List<String> headersAll(String name) {
            List<String> v = headers.get(name);
            return v == null ? Collections.emptyList() : v;
        }

        static SipMessage parse(String text) {
            int split = text.indexOf("\r\n\r\n");
            String head;
            SipMessage msg = new SipMessage();
            if (split >= 0) {
                head = text.substring(0, split);
                msg.body = text.substring(split + 4);
            } else {
                head = text;
            }
            String[] lines = head.split("\r?\n");
            if (lines.length == 0) return null;
            String first = lines[0].trim();
            if (first.startsWith("SIP/2.0")) {
                msg.isResponse = true;
                String[] parts = first.split(" ", 3);
                if (parts.length > 1) {
                    try { msg.status = Integer.parseInt(parts[1]); }
                    catch (Exception ignored) {}
                }
                if (parts.length > 2) msg.reason = parts[2];
            } else {
                String[] parts = first.split(" ");
                if (parts.length < 3) return null;
                msg.method = parts[0].toUpperCase(Locale.US);
                msg.uri = parts[1];
            }
            Map<String, String> compact = new HashMap<>();
            compact.put("v", "via"); compact.put("f", "from"); compact.put("t", "to");
            compact.put("i", "call-id"); compact.put("m", "contact");
            compact.put("l", "content-length"); compact.put("c", "content-type");
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon <= 0) continue;
                String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
                name = compact.getOrDefault(name, name);
                String value = lines[i].substring(colon + 1).trim();
                msg.headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            }
            return msg;
        }
    }
}
