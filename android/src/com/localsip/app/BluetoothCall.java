package com.localsip.app;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

/** Paired phone-to-phone voice. RFCOMM is the transport, not the headset route. */
final class BluetoothCall {
    interface Listener {
        void onIncoming(String name);
        void onConnected();
        void onEnded(String detail);
        void onListening(boolean active, String detail);
        void onLog(String line);
    }

    private static final UUID SERVICE = UUID.fromString("58de5e7e-2d1f-4acf-9a2a-1be9e92ee028");
    private final BluetoothAdapter adapter;
    private final AudioManager audio;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile BluetoothServerSocket server;
    private volatile int generation;
    private volatile Session current;
    private boolean starting;

    BluetoothCall(Context context, Listener listener) {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
        audio = context.getSystemService(AudioManager.class);
        this.listener = listener;
    }

    private static void close(Closeable c) {
        if (c != null) try { c.close(); } catch (Exception ignored) {}
    }

    synchronized void start() {
        if (starting || server != null) return;
        starting = true;
        int token = ++generation;
        new Thread(() -> {
            BluetoothServerSocket socket = null;
            try {
                socket = adapter.listenUsingRfcommWithServiceRecord("LocalSIP Voice", SERVICE);
                synchronized (this) {
                    if (token != generation) return;
                    starting = false;
                    server = socket;
                    listener.onListening(true, "正在等待已配对手机呼叫");
                }
                while (generation == token) {
                    BluetoothSocket peer = socket.accept();
                    synchronized (this) {
                        if (token != generation || current != null ||
                                peer.getRemoteDevice().getBondState() != BluetoothDevice.BOND_BONDED) {
                            close(peer);
                            continue;
                        }
                        current = new Session(peer.getRemoteDevice(), peer);
                        current.start();
                    }
                }
            } catch (Exception e) {
                synchronized (this) {
                    if (token != generation) return;
                    server = null;
                    starting = false;
                    listener.onListening(false, "蓝牙监听停止，请检查蓝牙和附近设备权限");
                }
            } finally { close(socket); }
        }, "bt-listen").start();
    }

    synchronized void stop() {
        generation++;
        starting = false;
        BluetoothServerSocket old = server;
        server = null;
        if (old != null) new Thread(() -> close(old), "bt-stop").start();
        if (current != null) current.finish("已结束蓝牙通话");
        listener.onListening(false, "双方先在系统蓝牙中配对，无需 Wi-Fi");
    }

    synchronized boolean call(BluetoothDevice peer) {
        if (current != null) return false;
        current = new Session(peer, null);
        current.start();
        return true;
    }

    synchronized void answer() {
        Session s = current;
        if (s == null || !s.protocol.accept()) return;
        new Thread(() -> {
            try { s.send(BtProtocol.ACCEPT); }
            catch (Exception e) { s.finish("蓝牙接听失败"); }
        }, "bt-answer").start();
    }

    synchronized void reject() { hangup(); }
    synchronized void hangup() { if (current != null) current.finish("蓝牙通话结束"); }
    synchronized void setMuted(boolean value) { if (current != null) current.muted = value; }

    private final class Session extends Thread {
        final BluetoothDevice peer;
        final BtProtocol protocol;
        final boolean outgoing;
        final ArrayBlockingQueue<byte[]> playback = new ArrayBlockingQueue<>(8);
        volatile BluetoothSocket socket;
        volatile boolean muted, active;
        OutputStream out;
        final Runnable timeout = () -> {
            if (!active) finish("蓝牙呼叫超时");
        };

        Session(BluetoothDevice peer, BluetoothSocket socket) {
            super("bt-call");
            this.peer = peer;
            this.socket = socket;
            outgoing = socket == null;
            protocol = new BtProtocol(outgoing);
            main.postDelayed(timeout, outgoing ? 60000 : 8000);
        }

        void send(int signal) throws IOException {
            if (current != this) return;
            out.write(signal);
            out.flush();
        }

        @Override public void run() {
            try {
                if (outgoing) {
                    socket = peer.createRfcommSocketToServiceRecord(SERVICE);
                    if (current != this) { close(socket); return; }
                    socket.connect();
                }
                DataInputStream in = new DataInputStream(socket.getInputStream());
                out = socket.getOutputStream();
                if (outgoing) send(BtProtocol.CALL);
                while (current == this) {
                    int type = in.read();
                    if (type < 0) break;
                    if (type == BtProtocol.AUDIO && active) {
                        byte[] frame = new byte[BtProtocol.SAMPLES];
                        in.readFully(frame);
                        if (!playback.offer(frame)) { playback.poll(); playback.offer(frame); }
                        continue;
                    }
                    if (!protocol.receive(type)) throw new IOException("蓝牙协议不兼容");
                    if (type == BtProtocol.CALL) {
                        synchronized (BluetoothCall.this) {
                            if (current != this) return;
                            main.removeCallbacks(timeout);
                            main.postDelayed(timeout, 60000);
                            String name = peer.getName();
                            listener.onIncoming(name == null ? "蓝牙手机" : name);
                        }
                    } else {
                        if (type == BtProtocol.ACCEPT) send(BtProtocol.ACK);
                        synchronized (BluetoothCall.this) {
                            if (current != this) return;
                            main.removeCallbacks(timeout);
                            active = true;
                            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
                            audio.setSpeakerphoneOn(false);
                            listener.onConnected();
                            new Thread(this::talk, "bt-mic").start();
                            new Thread(this::play, "bt-speaker").start();
                        }
                    }
                }
            } catch (Exception e) {
                if (current == this) listener.onLog("蓝牙通话：" + e.getClass().getSimpleName());
            } finally {
                finish(active ? "蓝牙连接已结束" : "蓝牙未接通，请确认对方已开启监听");
            }
        }

        void talk() {
            AudioRecord mic = null;
            try {
                int min = AudioRecord.getMinBufferSize(8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 8000,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 3200));
                mic.startRecording();
                short[] pcm = new short[BtProtocol.SAMPLES];
                byte[] frame = new byte[pcm.length+1];
                frame[0] = BtProtocol.AUDIO;
                while (current == this) {
                    int n = mic.read(pcm, 0, pcm.length);
                    if (n <= 0) throw new IOException("录音停止");
                    for (int i=0; i<pcm.length; i++) frame[i+1] = G711.encodeMuLaw(i<n && !muted ? pcm[i] : (short)0);
                    if (current == this) out.write(frame);
                }
            } catch (Exception e) { finish("蓝牙已断开或麦克风不可用"); }
            finally { if (mic != null) mic.release(); }
        }

        void play() {
            AudioTrack track = null;
            try {
                int min = AudioTrack.getMinBufferSize(8000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                track = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(8000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(Math.max(min,3200)).build();
                track.play();
                short[] pcm = new short[BtProtocol.SAMPLES];
                while (current == this) {
                    byte[] bytes = playback.poll(120, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (bytes == null) continue;
                    for (int i=0; i<pcm.length; i++) pcm[i]=G711.decodeMuLaw(bytes[i]);
                    if (track.write(pcm,0,pcm.length)<0) throw new IOException("播放停止");
                }
            } catch (Exception e) { finish("蓝牙语音播放失败"); }
            finally { if (track != null) track.release(); }
        }

        void finish(String reason) {
            synchronized (BluetoothCall.this) {
                if (current != this) return;
                current = null;
                main.removeCallbacks(timeout);
                new Thread(() -> close(socket), "bt-close").start();
                if (active) {
                    try {
                        audio.setSpeakerphoneOn(false);
                        audio.setMode(AudioManager.MODE_NORMAL);
                    } catch (RuntimeException e) { listener.onLog("蓝牙音频路由重置失败"); }
                }
                listener.onEnded(reason);
            }
        }
    }
}
