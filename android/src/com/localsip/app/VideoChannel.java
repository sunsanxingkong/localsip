package com.localsip.app;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * App-to-app video side channel: JPEG frames chunked over UDP 5063.
 * Header: magic(2) frameId(2) chunkIdx(1) chunkCount(1).
 * A header alone with index and count zero means camera off (ignored by 2.6).
 */
final class VideoChannel {
    interface Listener {
        void onFrame(byte[] jpeg);
        void onCameraOff();
        void onLog(String line);
    }

    static final int PORT = 5063;
    private static final int CHUNK = 1100;
    private final Listener listener;
    private volatile Call current;

    VideoChannel(Listener listener) {
        this.listener = listener;
    }

    synchronized void start(String peerIp) {
        if (current != null && current.ip.equals(peerIp)) return;
        stop();
        if (peerIp == null || peerIp.isEmpty()) return;
        current = new Call(peerIp);
        new Thread(current::receive, "video-rx").start();
    }

    synchronized void stop() {
        Call old = current;
        current = null;
        if (old != null) {
            old.tx.shutdownNow();
            DatagramSocket socket = old.socket;
            if (socket != null) socket.close();
        }
    }

    void sendFrame(byte[] jpeg) {
        Call call = current;
        if (call != null && jpeg != null && jpeg.length > 0 && jpeg.length <= 255 * CHUNK) {
            call.tx.execute(() -> call.send(jpeg));
        }
    }

    void sendCameraOff() {
        Call call = current;
        if (call != null) call.tx.execute(() -> call.send(null));
    }

    // Each call owns its socket and receive state, independent of camera toggles.
    private final class Call {
        final String ip;
        // Do not build up a backlog of camera frames on a slow network.
        final ThreadPoolExecutor tx = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), r -> new Thread(r, "video-tx"),
                new ThreadPoolExecutor.DiscardOldestPolicy());
        volatile DatagramSocket socket;
        InetAddress peer;
        int frameId;

        Call(String ip) { this.ip = ip; }

        void receive() {
            try {
                peer = InetAddress.getByName(ip);
                synchronized (VideoChannel.this) {
                    if (current != this) return;
                    socket = new DatagramSocket(PORT);
                }
                try (DatagramSocket s = socket) {
                    Assembler frames = new Assembler(listener);
                    byte[] buf = new byte[CHUNK + 7];
                    while (current == this) {
                        DatagramPacket packet = new DatagramPacket(buf, buf.length);
                        s.receive(packet);
                        if (current == this && peer.equals(packet.getAddress())) {
                            frames.handle(buf, packet.getLength());
                        }
                    }
                }
            } catch (Exception e) {
                synchronized (VideoChannel.this) {
                    if (current != this) return;
                    stop();
                }
                listener.onLog("视频通道接收失败: " + e);
            }
        }

        void send(byte[] jpeg) {
            DatagramSocket s = socket;
            if (s == null || current != this) return;
            int id = ++frameId;
            int count = jpeg == null ? 0 : (jpeg.length + CHUNK - 1) / CHUNK;
            byte[] data = new byte[CHUNK + 6];
            data[0] = 'L';
            data[1] = 'V';
            data[2] = (byte) (id >> 8);
            data[3] = (byte) id;
            data[5] = (byte) count;
            try {
                // Repeat the small off notice; all copies carry the same sequence.
                for (int i = 0; i < (count == 0 ? 3 : count); i++) {
                    int n = 0;
                    if (jpeg != null) {
                        n = Math.min(CHUNK, jpeg.length - i * CHUNK);
                        data[4] = (byte) i;
                        System.arraycopy(jpeg, i * CHUNK, data, 6, n);
                    }
                    s.send(new DatagramPacket(data, 6 + n, peer, PORT));
                }
            } catch (Exception e) {
                if (current == this) listener.onLog("视频发送失败: " + e);
            }
        }
    }

    static final class Assembler {
        private final Listener listener;
        private final Map<Integer, byte[][]> partial = new LinkedHashMap<>();
        private int last = -1;

        Assembler(Listener listener) { this.listener = listener; }

        void handle(byte[] data, int len) {
            if (len < 6 || len > CHUNK + 6 || data[0] != 'L' || data[1] != 'V') return;
            int id = ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
            // Signed 16-bit distance handles wraparound and late pre-off frames.
            if (last != -1 && (short) (id - last) <= 0) return;
            int idx = data[4] & 0xFF;
            int count = data[5] & 0xFF;
            if (count == 0 && idx == 0 && len == 6) {
                last = id;
                partial.keySet().removeIf(seq -> (short) (seq - id) <= 0);
                listener.onCameraOff();
                return;
            }
            if (idx >= count || len == 6) return;
            byte[][] chunks = partial.get(id);
            if (chunks == null) {
                if (partial.size() == 4) partial.remove(partial.keySet().iterator().next());
                chunks = new byte[count][];
                partial.put(id, chunks);
            }
            if (chunks.length != count || chunks[idx] != null) return;
            chunks[idx] = Arrays.copyOfRange(data, 6, len);
            int total = 0;
            for (byte[] c : chunks) {
                if (c == null) return;
                total += c.length;
            }
            partial.remove(id);
            byte[] jpeg = new byte[total];
            int pos = 0;
            for (byte[] c : chunks) {
                System.arraycopy(c, 0, jpeg, pos, c.length);
                pos += c.length;
            }
            last = id;
            listener.onFrame(jpeg);
        }
    }
}
