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
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.concurrent.LinkedBlockingQueue;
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
        void onLog(String line);
    }

    static final int PORT = 8443;

    // Self-signed PKCS12 generated at build time (see build.sh /
    // CertData.java, which is not committed). Browsers warn once;
    // the guest taps "continue" and gets a secure context, which
    // is what unlocks microphone access on a LAN address.
    private static final String CERT_B64 = CertData.CERT_B64;

    private final Context context;
    private final Listener listener;
    private volatile boolean running;
    private SSLServerSocket serverSocket;
    private Socket guestSocket;
    private OutputStream guestOut;
    private final Object sendLock = new Object();
    private volatile boolean guestConnected;
    private volatile boolean inCall;
    private AudioRecord recorder;
    private AudioTrack player;
    private Thread sendThread;
    private Thread playThread;
    private final LinkedBlockingQueue<byte[]> playQueue = new LinkedBlockingQueue<>();

    WebGuestServer(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    boolean isRunning() { return running; }
    boolean isGuestConnected() { return guestConnected; }
    boolean isInCall() { return inCall; }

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
            serverSocket.bind(new InetSocketAddress(PORT));
            listener.onLog("网页通话服务已开 https://本机IP:" + PORT + "/");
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
                // one guest at a time: replace any previous guest
                closeGuest();
                synchronized (this) {
                    guestSocket = socket;
                    guestOut = out;
                    guestConnected = true;
                }
                listener.onGuestConnected(
                        socket.getInetAddress().getHostAddress());
                wsLoop(socket, in);
                boolean wasInCall = inCall;
                stopAudio();
                synchronized (this) {
                    if (guestSocket == socket) {
                        guestSocket = null;
                        guestOut = null;
                        guestConnected = false;
                    }
                }
                if (wasInCall) listener.onGuestHangup("网页访客已挂断");
                listener.onGuestDisconnected();
            } else {
                byte[] body = PAGE.getBytes(StandardCharsets.UTF_8);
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
            try { socket.close(); } catch (Exception ignored) {}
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
            if (len > 1_000_000) return;
            byte[] mask = new byte[4];
            if (masked) readFully(in, mask);
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }
            switch (opcode) {
                case 1: // text
                    handleText(new String(payload, StandardCharsets.UTF_8).trim());
                    break;
                case 2: // binary audio PCM16 8k
                    if (inCall) playQueue.offer(payload);
                    break;
                case 8: // close
                    return;
                case 9: // ping
                    wsSend(0xA, payload);
                    break;
                default:
                    break;
            }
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

    private void wsSend(int opcode, byte[] payload) {
        synchronized (sendLock) {
            OutputStream out = guestOut;
            if (out == null) return;
            try {
                out.write(0x80 | opcode);
                if (payload.length < 126) {
                    out.write(payload.length);
                } else if (payload.length < 65536) {
                    out.write(126);
                    out.write(payload.length >> 8);
                    out.write(payload.length);
                } else {
                    out.write(127);
                    for (int i = 7; i >= 0; i--) {
                        out.write((int) ((long) payload.length >> (8 * i)));
                    }
                }
                out.write(payload);
                out.flush();
            } catch (Exception ignored) {}
        }
    }

    private void wsSendText(String text) {
        wsSend(1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void handleText(String text) {
        switch (text) {
            case "CALL":
                listener.onGuestCallRequest();
                break;
            case "ACCEPT":
                inCall = true;
                startAudio();
                listener.onGuestAccepted();
                break;
            case "REJECT":
                stopAudio();
                listener.onGuestHangup("网页访客拒绝接听");
                break;
            case "BYE":
                stopAudio();
                listener.onGuestHangup("网页访客已挂断");
                break;
            default:
                break;
        }
    }

    // ---------------- call control (from app UI) ----------------

    void callGuest() {
        wsSendText("RING");
    }

    void acceptGuestCall() {
        inCall = true;
        wsSendText("ACCEPT");
        startAudio();
    }

    void rejectGuestCall() {
        wsSendText("REJECT");
        stopAudio();
    }

    void hangupGuest() {
        wsSendText("BYE");
        stopAudio();
    }

    private synchronized void closeGuest() {
        try {
            if (guestSocket != null) guestSocket.close();
        } catch (Exception ignored) {}
        guestSocket = null;
        guestOut = null;
        guestConnected = false;
    }

    // ---------------- audio bridge ----------------

    private synchronized void startAudio() {
        if (sendThread != null && sendThread.isAlive()) return;
        AudioManager am = (AudioManager) context.getSystemService(
                Context.AUDIO_SERVICE);
        if (am != null) am.setMode(AudioManager.MODE_IN_COMMUNICATION);
        sendThread = new Thread(this::sendLoop, "web-audio-send");
        playThread = new Thread(this::playLoop, "web-audio-play");
        sendThread.setDaemon(true);
        playThread.setDaemon(true);
        sendThread.start();
        playThread.start();
    }

    private synchronized void stopAudio() {
        inCall = false;
        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            recorder.release();
            recorder = null;
        }
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            player.release();
            player = null;
        }
        playQueue.clear();
        AudioManager am = (AudioManager) context.getSystemService(
                Context.AUDIO_SERVICE);
        if (am != null) {
            am.setMode(AudioManager.MODE_NORMAL);
            am.setSpeakerphoneOn(false);
        }
    }

    private void sendLoop() {
        int minBuf = AudioRecord.getMinBufferSize(8000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        try {
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    8000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, 3200));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) return;
            recorder.startRecording();
        } catch (SecurityException e) {
            return;
        }
        byte[] pcm = new byte[640]; // 40 ms
        while (inCall) {
            int read = recorder.read(pcm, 0, pcm.length);
            if (read <= 0) {
                if (!inCall) break;
                continue;
            }
            byte[] frame = new byte[read];
            System.arraycopy(pcm, 0, frame, 0, read);
            wsSend(2, frame);
        }
    }

    private void playLoop() {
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
        while (inCall) {
            try {
                byte[] frame = playQueue.poll(500,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
                if (frame != null && player != null) {
                    player.write(frame, 0, frame.length);
                }
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    // ---------------- guest web page ----------------

    private static final String PAGE =
            "<!doctype html><html lang=zh><head><meta charset=utf-8>"
            + "<meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<title>LocalSIP 网页通话</title><style>"
            + "body{font-family:sans-serif;background:linear-gradient(#263238,#00695c);"
            + "color:#fff;text-align:center;margin:0;padding:48px 20px}"
            + "h1{font-size:28px}#status{color:#b2dfdb;font-size:17px;min-height:24px}"
            + "button{font-size:20px;padding:16px 34px;border:0;border-radius:999px;"
            + "margin:10px;color:#fff;cursor:pointer}"
            + ".call{background:#2e7d32}.hang{background:#c62828}"
            + ".avatar{width:110px;height:110px;border-radius:50%;background:#00897b;"
            + "font-size:52px;line-height:110px;margin:20px auto}</style></head><body>"
            + "<div class=avatar>☎</div><h1>LocalSIP 网页通话</h1>"
            + "<p id=status>连接中…</p>"
            + "<button id=btnCall class=call>📞 开始通话</button>"
            + "<button id=btnAccept class=call style='display:none'>📞 接听</button>"
            + "<button id=btnHang class=hang style='display:none'>挂断</button>"
            + "<script>"
            + "var ws,ctx,stream,proc,nextTime=0,inCall=false,ringTimer=null;"
            + "var st=document.getElementById('status');"
            + "var bCall=document.getElementById('btnCall');"
            + "var bAcc=document.getElementById('btnAccept');"
            + "var bHang=document.getElementById('btnHang');"
            + "function setStatus(t){st.textContent=t;}"
            + "function show(call,acc,hang){bCall.style.display=call?'':'none';"
            + "bAcc.style.display=acc?'':'none';bHang.style.display=hang?'':'none';}"
            + "function connect(){ws=new WebSocket('wss://'+location.host+'/ws');"
            + "ws.binaryType='arraybuffer';"
            + "ws.onopen=function(){setStatus('已连接，点「开始通话」就能打');"
            + "if(location.search.indexOf('auto=1')>=0){bCall.click();}};"
            + "ws.onclose=function(){setStatus('连接断开，刷新页面重连');stopAudio();show(true,false,false);};"
            + "ws.onmessage=function(ev){"
            + "if(typeof ev.data==='string'){handleText(ev.data);}else{playPcm(ev.data);}};}"
            + "function handleText(t){"
            + "if(t==='RING'){setStatus('对方来电…');show(false,true,true);beep();"
            + "ringTimer=setInterval(beep,2000);"
            + "if(location.search.indexOf('auto=1')>=0){bAcc.click();}}"
            + "else if(t==='ACCEPT'){inCall=true;setStatus('通话中');show(false,false,true);}"
            + "else if(t==='REJECT'){setStatus('对方拒绝');stopAudio();show(true,false,false);}"
            + "else if(t==='BYE'){setStatus('对方已挂断');stopAudio();show(true,false,false);}}"
            + "function beep(){try{var c=new (window.AudioContext||window.webkitAudioContext)();"
            + "var o=c.createOscillator(),g=c.createGain();o.frequency.value=880;"
            + "g.gain.value=0.08;o.connect(g);g.connect(c.destination);o.start();"
            + "o.stop(c.currentTime+0.4);}catch(e){}}"
            + "function startAudio(){return navigator.mediaDevices.getUserMedia({audio:"
            + "{echoCancellation:true,noiseSuppression:true,autoGainControl:true}})"
            + ".then(function(s){stream=s;"
            + "ctx=new (window.AudioContext||window.webkitAudioContext)();"
            + "var src=ctx.createMediaStreamSource(s);"
            + "proc=ctx.createScriptProcessor(4096,1,1);"
            + "proc.onaudioprocess=function(e){if(!inCall)return;"
            + "var input=e.inputBuffer.getChannelData(0);"
            + "var ratio=ctx.sampleRate/8000;"
            + "var outLen=Math.floor(input.length/ratio);"
            + "var pcm=new Int16Array(outLen);"
            + "for(var i=0;i<outLen;i++){var sum=0,n=0;"
            + "var start=Math.floor(i*ratio),end=Math.floor((i+1)*ratio);"
            + "for(var j=start;j<end&&j<input.length;j++){sum+=input[j];n++;}"
            + "var v=n?sum/n:0;v=Math.max(-1,Math.min(1,v));"
            + "pcm[i]=v<0?v*32768:v*32767;}"
            + "if(ws&&ws.readyState===1)ws.send(pcm.buffer);};"
            + "src.connect(proc);proc.connect(ctx.destination);"
            + "if(navigator.wakeLock)navigator.wakeLock.request('screen').catch(function(){});"
            + "});}"
            + "function playPcm(buf){if(!ctx||!inCall)return;"
            + "var pcm=new Int16Array(buf);"
            + "var audioBuf=ctx.createBuffer(1,pcm.length,8000);"
            + "var ch=audioBuf.getChannelData(0);"
            + "for(var i=0;i<pcm.length;i++)ch[i]=pcm[i]/32768;"
            + "var src=ctx.createBufferSource();src.buffer=audioBuf;"
            + "src.connect(ctx.destination);"
            + "var now=ctx.currentTime;"
            + "if(nextTime<now+0.05)nextTime=now+0.05;"
            + "src.start(nextTime);nextTime+=audioBuf.duration;}"
            + "function stopAudio(){inCall=false;"
            + "if(ringTimer){clearInterval(ringTimer);ringTimer=null;}"
            + "if(proc){try{proc.disconnect();}catch(e){}proc=null;}"
            + "if(stream){stream.getTracks().forEach(function(t){t.stop();});stream=null;}"
            + "if(ctx){try{ctx.close();}catch(e){}ctx=null;}nextTime=0;}"
            + "bCall.onclick=function(){setStatus('请求麦克风…');"
            + "startAudio().then(function(){inCall=true;ws.send('CALL');"
            + "setStatus('呼叫中，等待对方接听…');show(false,false,true);})"
            + ".catch(function(e){setStatus('麦克风被拒绝，请允许后重试');});};"
            + "bAcc.onclick=function(){if(ringTimer){clearInterval(ringTimer);ringTimer=null;}"
            + "startAudio().then(function(){inCall=true;ws.send('ACCEPT');"
            + "setStatus('通话中');show(false,false,true);})"
            + ".catch(function(e){setStatus('麦克风被拒绝，请允许后重试');});};"
            + "bHang.onclick=function(){try{ws.send('BYE');}catch(e){}"
            + "stopAudio();setStatus('已挂断');show(true,false,false);};"
            + "connect();"
            + "</script></body></html>";
}
