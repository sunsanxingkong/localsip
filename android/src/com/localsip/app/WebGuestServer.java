package com.localsip.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ArrayBlockingQueue;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * Lets a person WITHOUT the app join a call from their phone browser.
 *
 * This phone runs a tiny HTTPS + WebSocket server on the LAN. The guest
 * opens https://<this phone's LAN IP>:8443/ (accepting the self-signed
 * certificate warning once), taps call/accept, and audio flows as raw
 * 8 kHz PCM16 over the WebSocket, bridged to this phone's mic/speaker.
 * No internet, no account, nothing to install on the guest side.
 */
final class WebGuestServer {
    interface Listener {
        void onGuestConnected(String ip);
        void onGuestCallRequest();
        void onGuestAccepted();
        void onGuestHangup(String detail);
        void onGuestDisconnected();
        void onGuestListRequest();
        void onGuestCallDevice(String ext, String ip, int port);
        void onGuestDtmf(char digit);
        void onGuestVideo(byte[] jpeg);
        void onGuestCameraOff();
        void onLog(String line);
    }

    static final int PORT = 8443;
    static volatile int activePort = PORT;

    // Self-signed PKCS12 generated at build time (see build.sh /
    // CertData.java, which is not committed). Browsers warn once;
    // the guest taps "continue" and gets a secure context, which
    // is what unlocks microphone access on a LAN address.
    private static final String CERT_B64 = CertData.CERT_B64;

    private final Context context;
    private final Listener listener;
    private volatile boolean running;
    private SSLServerSocket serverSocket;
    private volatile Socket guestSocket;
    private volatile Writer writer;
    private volatile boolean guestConnected;
    private volatile boolean inCall;
    private volatile int audioSession;
    private volatile boolean muted;
    private final LinkedBlockingQueue<byte[]> playQueue = new LinkedBlockingQueue<>(12);
    private final LinkedBlockingQueue<byte[]> bridgeQueue =
            new LinkedBlockingQueue<>(12);
    private volatile boolean bridgeMode;
    private volatile boolean ringPending;
    private boolean incoming, outgoing;
    private byte[] page;

    WebGuestServer(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    boolean isRunning() { return running; }
    boolean isGuestConnected() { return guestConnected; }
    boolean isInCall() { return inCall; }
    void setMuted(boolean value) { muted = value; }

    synchronized void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::acceptLoop, "web-guest-server");
        t.setDaemon(true);
        t.start();
    }

    synchronized void stop() {
        running = false;
        stopAudio();
        closeGuest();
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {}
        serverSocket = null;
    }

    private void acceptLoop() {
        try {
            try (InputStream html = context.getAssets().open("guest.html")) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int n;
                while ((n = html.read(buffer)) != -1) body.write(buffer, 0, n);
                page = body.toByteArray();
            }
            byte[] p12 = Base64.decode(CERT_B64, Base64.DEFAULT);
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(new ByteArrayInputStream(p12), "localsip".toCharArray());
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(
                    KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, "localsip".toCharArray());
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(kmf.getKeyManagers(), null, null);
            serverSocket = (SSLServerSocket) ssl.getServerSocketFactory()
                    .createServerSocket();
            serverSocket.setReuseAddress(true);
            Exception bindError = null;
            for (int port = PORT; port < PORT + 8; port++) {
                try {
                    serverSocket.bind(new InetSocketAddress(port));
                    activePort = port;
                    bindError = null;
                    break;
                } catch (Exception e) {
                    bindError = e;
                }
            }
            if (bindError != null) throw bindError;
            listener.onLog("网页通话服务已开 https://本机IP:" + activePort + "/");
        } catch (Exception e) {
            running = false;
            listener.onLog("网页通话服务启动失败: " + e);
            return;
        }
        while (running) {
            try {
                SSLSocket socket = (SSLSocket) serverSocket.accept();
                Thread t = new Thread(() -> handleConnection(socket),
                        "web-guest-conn");
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                if (running) listener.onLog("web accept error: " + e);
            }
        }
    }

    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String headers = readHeaders(in);
            if (headers == null) {
                socket.close();
                return;
            }
            if (headers.toLowerCase().contains("upgrade: websocket")) {
                String key = headerValue(headers, "sec-websocket-key");
                String accept = websocketAccept(key);
                String response = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.UTF_8));
                out.flush();
                socket.setSoTimeout(0);
                socket.setTcpNoDelay(true);
                synchronized (this) {
                    // Another page must not inherit an answered call or its camera.
                    if (!running || incoming || outgoing || inCall) {
                        socket.close();
                        return;
                    }
                    closeGuest();
                    guestSocket = socket;
                    writer = new Writer(socket, out);
                    guestConnected = true;
                    listener.onGuestConnected(socket.getInetAddress().getHostAddress());
                }
                wsLoop(socket, in);
            } else if (headers.startsWith("GET /ui/")) {
                serveUi(headers.split(" ", 3)[1].substring(1).split("\\?", 2)[0], out);
            } else {
                byte[] body = page;
                String response = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/html; charset=utf-8\r\n"
                        + "Content-Length: " + body.length + "\r\n"
                        + "Cache-Control: no-store\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                socket.close();
            }
        } catch (Exception e) {
            if (guestSocket == socket) listener.onLog("网页连接中断: " + e);
        } finally {
            synchronized (this) {
                if (guestSocket == socket) {
                    boolean active = inCall || incoming || outgoing || bridgeMode;
                    closeGuest();
                    if (active) {
                        stopAudio();
                        listener.onGuestHangup("网页访客已断开");
                    }
                    listener.onGuestDisconnected();
                }
            }
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    // Compose and Skiko are local assets. Never load the demo site or depend on
    // an Internet connection. Stream large Wasm modules rather than buffering.
    private void serveUi(String path, OutputStream out) throws Exception {
        InputStream resource = null;
        boolean compressed = false;
        if (path.matches("ui/[A-Za-z0-9_./-]+") && !path.contains("..")) {
            if (path.endsWith(".wasm")) {
                try {
                    resource = context.getAssets().open(path + ".gzip.bin");
                    compressed = true;
                } catch (java.io.IOException missing) { /* development builds */ }
            }
            if (resource == null) {
                try { resource = context.getAssets().open(path); }
                catch (java.io.IOException missing) { /* HTML fallback remains usable */ }
            }
        }
        if (resource == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            return;
        }
        try (InputStream file = resource) {
            String type = path.endsWith(".wasm") ? "application/wasm"
                    : path.endsWith(".js") || path.endsWith(".mjs") ? "text/javascript"
                    : path.endsWith(".html") ? "text/html; charset=utf-8"
                    : path.endsWith(".txt") ? "text/plain; charset=utf-8"
                    : path.endsWith(".css") ? "text/css" : "application/octet-stream";
            String header = "HTTP/1.1 200 OK\r\nContent-Type: " + type
                    + (compressed ? "\r\nContent-Encoding: gzip" : "")
                    + "\r\nContent-Length: " + file.available()
                    + "\r\nCache-Control: private, max-age=" + (path.endsWith(".html") ? 0 : 3600)
                    + "\r\nConnection: close\r\n\r\n";
            out.write(header.getBytes(StandardCharsets.US_ASCII));
            byte[] buffer = new byte[32768];
            int n;
            while ((n = file.read(buffer)) != -1) out.write(buffer, 0, n);
            out.flush();
        }
    }

    private String readHeaders(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int matched = 0;
        int b;
        while ((b = in.read()) != -1) {
            sb.append((char) b);
            if (sb.length() > 16384) return null;
            if ((matched == 0 && b == '\r') || (matched == 1 && b == '\n')
                    || (matched == 2 && b == '\r') || (matched == 3 && b == '\n')) {
                matched++;
                if (matched == 4) return sb.toString();
            } else {
                matched = (b == '\r') ? 1 : 0;
            }
        }
        return null;
    }

    private String headerValue(String headers, String name) {
        for (String line : headers.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim()
                    .equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return "";
    }

    private String websocketAccept(String key) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] digest = sha1.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                .getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(digest, Base64.NO_WRAP);
    }

    // ---------------- WebSocket ----------------

    private void wsLoop(Socket socket, InputStream in) throws Exception {
        ByteArrayOutputStream fragments = null;
        int messageType = 0;
        while (running && guestSocket == socket) {
            int b0 = in.read();
            if (b0 == -1) return;
            int b1 = in.read();
            if (b1 == -1) return;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = (readByte(in) << 8) | readByte(in);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
            }
            if (len < 0 || len > 1_000_000) return;
            byte[] mask = new byte[4];
            if (masked) readFully(in, mask);
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }
            if (opcode < 8 && ((b0 & 128) == 0 || opcode == 0)) {
                if (opcode != 0) {
                    messageType = opcode;
                    fragments = new ByteArrayOutputStream();
                }
                if (fragments == null || fragments.size() + len > 1_000_000) return;
                fragments.write(payload);
                if ((b0 & 128) == 0) continue;
                payload = fragments.toByteArray();
                opcode = messageType;
                fragments = null;
            }
            synchronized (this) {
                if (socket != guestSocket) return;
                if (opcode == 8) return;
                dispatch(opcode, payload);
            }
        }
    }

    private void dispatch(int opcode, byte[] payload) {
            switch (opcode) {
                case 1: // text
                    handleText(new String(payload, StandardCharsets.UTF_8).trim());
                    break;
                case 2: // binary audio PCM16 8k
                    if (inCall && bridgeMode) {
                        bridgeQueue.offer(payload);
                    } else if (inCall) {
                        playQueue.offer(payload);
                    }
                    break;
                case 9: // ping
                    wsSend(0xA, payload);
                    break;
                default:
                    break;
            }
    }

    private int readByte(InputStream in) throws Exception {
        int b = in.read();
        if (b == -1) throw new java.io.EOFException();
        return b;
    }

    private void readFully(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n == -1) throw new java.io.EOFException();
            off += n;
        }
    }

    // Exactly one background writer per socket. Never write TLS from the UI
    // thread, interleave frame bytes, or forward a previous guest's queue.
    private final class Writer extends Thread {
        final ArrayBlockingQueue<byte[]> frames = new ArrayBlockingQueue<>(24);
        final Socket socket;
        final OutputStream out;

        Writer(Socket socket, OutputStream out) {
            super("web-guest-tx");
            this.socket = socket;
            this.out = out;
            setDaemon(true);
            start();
        }

        void enqueue(int opcode, byte[] payload, boolean media) {
            if (media && frames.size() >= 3) return; // prefer live media to a backlog
            int len = payload.length, header = len < 126 ? 2 : len < 65536 ? 4 : 10;
            byte[] frame = new byte[header + len];
            frame[0] = (byte) (128 | opcode);
            frame[1] = (byte) (header == 2 ? len : header == 4 ? 126 : 127);
            for (int i = header - 1; i >= 2; i--, len >>>= 8) frame[i] = (byte) len;
            System.arraycopy(payload, 0, frame, header, payload.length);
            if (!frames.offer(frame) && !media) {
                listener.onLog("网页连接发送拥堵，正在断开");
                interrupt();
            }
        }

        @Override public void run() {
            try {
                while (!isInterrupted()) {
                    out.write(frames.take());
                    out.flush();
                }
            } catch (InterruptedException stopped) {
                interrupt();
            } catch (Exception e) {
                if (guestSocket == socket) listener.onLog("网页发送失败: " + e);
            } finally {
                try { socket.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void wsSend(int opcode, byte[] payload) {
        Writer tx = writer;
        if (tx != null) tx.enqueue(opcode, payload, opcode == 2);
    }

    private void wsSendText(String text) {
        wsSend(1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void handleText(String text) {
        if (text.startsWith("CALLTO:")) {
            if (incoming || outgoing || inCall) return;
            String[] parts = text.substring(7).split("\\|");
            if (parts.length == 3) {
                try {
                    int port = Integer.parseInt(parts[2]);
                    incoming = true;
                    listener.onGuestCallDevice(parts[0], parts[1], port);
                } catch (NumberFormatException ignored) {}
            }
            return;
        }
        if (text.startsWith("VID:")) {
            if (!inCall || bridgeMode) return;
            try {
                listener.onGuestVideo(android.util.Base64.decode(
                        text.substring(4), android.util.Base64.DEFAULT));
            } catch (Exception ignored) {}
            return;
        }
        if (text.startsWith("DTMF:") && text.length() == 6) {
            listener.onGuestDtmf(text.charAt(5));
            return;
        }
        switch (text) {
            case "VIDEO_OFF":
                if (inCall && !bridgeMode) listener.onGuestCameraOff();
                break;
            case "CALL":
                if (incoming || outgoing || inCall) return;
                incoming = true;
                listener.onGuestCallRequest();
                break;
            case "LIST":
                listener.onGuestListRequest();
                break;
            case "RINGING":
                ringPending = false;
                break;
            case "ACCEPT":
                if (!outgoing) return;
                outgoing = false;
                ringPending = false;
                inCall = true;
                wsSendText("ACCEPT");
                startAudio();
                listener.onGuestAccepted();
                break;
            case "REJECT":
                if (!outgoing) return;
                ringPending = false;
                stopAudio();
                listener.onGuestHangup("网页访客拒绝接听");
                break;
            case "BYE":
                if (!incoming && !outgoing && !inCall && !bridgeMode) return;
                ringPending = false;
                stopAudio();
                listener.onGuestHangup("网页访客已挂断");
                break;
            default:
                break;
        }
    }

    /** Send host-discovered device list to the guest page. */
    void sendDevices(String encoded) {
        wsSendText("DEVICES:" + encoded);
    }

    synchronized void sendVideo(byte[] jpeg) {
        if (writer == null || !inCall || bridgeMode) return;
        String text = "VID:" + Base64.encodeToString(jpeg, Base64.NO_WRAP);
        writer.enqueue(1, text.getBytes(StandardCharsets.UTF_8), true);
    }

    synchronized void sendCameraOff() {
        if (inCall && !bridgeMode) wsSendText("VIDEO_OFF");
    }

    /** Bridge mode: guest audio goes to a SIP device via the host. */
    synchronized boolean startBridge() {
        if (!incoming) return false;
        bridgeMode = true;
        bridgeQueue.clear();
        return true;
    }

    synchronized void bridgeConnected() {
        if (!bridgeMode || !incoming) return;
        incoming = false;
        inCall = true;
        wsSendText("ACCEPT");
    }

    LinkedBlockingQueue<byte[]> bridgeQueue() {
        return bridgeQueue;
    }

    synchronized void sendPcm(byte[] pcm) {
        if (bridgeMode && inCall) wsSend(2, pcm);
    }

    boolean isBridgeMode() {
        return bridgeMode;
    }

    // ---------------- call control (from app UI) ----------------

    synchronized boolean callGuest() {
        if (!guestConnected || inCall || incoming || outgoing) return false;
        outgoing = true;
        ringPending = true;
        int session = audioSession;
        wsSendText("RING");
        Thread retry = new Thread(() -> {
            for (int i = 0; i < 15 && ringPending && guestConnected
                    && !inCall; i++) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                synchronized (this) {
                    if (session != audioSession || !ringPending || !outgoing) return;
                    wsSendText("RING");
                }
            }
        }, "web-ring-retry");
        retry.setDaemon(true);
        retry.start();
        return true;
    }

    synchronized boolean acceptGuestCall() {
        if (!incoming || bridgeMode || !guestConnected) return false;
        incoming = false;
        inCall = true;
        wsSendText("ACCEPT");
        startAudio();
        return true;
    }

    synchronized void rejectGuestCall() {
        ringPending = false;
        wsSendText("REJECT");
        stopAudio();
    }

    synchronized void hangupGuest() {
        ringPending = false;
        wsSendText("BYE");
        stopAudio();
    }

    private synchronized void closeGuest() {
        if (writer != null) writer.interrupt();
        guestSocket = null;
        writer = null;
        guestConnected = false;
    }

    // ---------------- audio bridge ----------------

    private synchronized void startAudio() {
        int session = ++audioSession;
        AudioManager am = (AudioManager) context.getSystemService(
                Context.AUDIO_SERVICE);
        if (am != null) am.setMode(AudioManager.MODE_IN_COMMUNICATION);
        Thread sendThread = new Thread(() -> sendLoop(session), "web-audio-send");
        Thread playThread = new Thread(() -> playLoop(session), "web-audio-play");
        sendThread.setDaemon(true);
        playThread.setDaemon(true);
        sendThread.start();
        playThread.start();
    }

    private synchronized void stopAudio() {
        audioSession++;
        ringPending = incoming = outgoing = muted = false;
        inCall = false;
        bridgeMode = false;
        bridgeQueue.clear();
        playQueue.clear();
        AudioManager am = (AudioManager) context.getSystemService(
                Context.AUDIO_SERVICE);
        if (am != null) {
            am.setMode(AudioManager.MODE_NORMAL);
            am.setSpeakerphoneOn(false);
        }
    }

    private void sendLoop(int session) {
        AudioRecord recorder = null;
        try {
            int minBuf = AudioRecord.getMinBufferSize(8000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    8000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, 3200));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("麦克风未就绪");
            }
            recorder.startRecording();
            byte[] pcm = new byte[640]; // 40 ms
            while (inCall && session == audioSession) {
                int read = recorder.read(pcm, 0, pcm.length);
                if (read < 0) break;
                synchronized (this) {
                    if (session != audioSession) break;
                    if (!muted && read > 0) wsSend(2, java.util.Arrays.copyOf(pcm, read));
                }
            }
        } catch (RuntimeException e) {
            listener.onLog("网页通话麦克风不可用: " + e);
        } finally {
            if (recorder != null) recorder.release();
        }
    }

    private void playLoop(int session) {
        AudioTrack player = null;
        try {
        int minBuf = AudioTrack.getMinBufferSize(8000,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        player = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(8000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(Math.max(minBuf, 6400))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        player.play();
        while (inCall && session == audioSession) {
                byte[] frame = playQueue.poll(80,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
                if (frame != null && session == audioSession) {
                    player.write(frame, 0, frame.length);
                }
        }
        } catch (Exception e) {
            listener.onLog("网页通话播放失败: " + e);
        } finally {
            if (player != null) player.release();
        }
    }
}
