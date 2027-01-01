package com.localsip.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Random;

/**
 * RTP audio: 8 kHz mono, G.711 mu-law, 20 ms packets (160 samples).
 * Sends microphone audio to the peer and plays received audio.
 */
final class RtpAudio {
    private final Context context;
    private final DatagramSocket socket;
    private final InetAddress remoteIp;
    private final int remotePort;
    private volatile boolean running;
    private volatile boolean muted;
    private volatile long lastPacketAt;

    long lastPacketAt() { return lastPacketAt; }
    private AudioRecord recorder;
    private AudioTrack player;
    interface PcmSink { void onPcm(byte[] pcm); }
    private volatile PcmSink pcmSink;
    private volatile java.util.concurrent.BlockingQueue<byte[]> pcmSource;

    /** Bridge mode: received audio goes to sink, sent audio comes from source. */
    void setBridge(PcmSink sink,
                   java.util.concurrent.BlockingQueue<byte[]> source) {
        this.pcmSink = sink;
        this.pcmSource = source;
    }
    private Thread sendThread;
    private Thread recvThread;
    private final int ssrc = new Random().nextInt();

    RtpAudio(Context context, DatagramSocket socket, String remoteIp, int remotePort)
            throws Exception {
        this.context = context.getApplicationContext();
        this.socket = socket;
        this.remoteIp = InetAddress.getByName(remoteIp);
        this.remotePort = remotePort;
    }

    void setMuted(boolean muted) {
        this.muted = muted;
    }

    void start() {
        if (running) return;
        running = true;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) am.setMode(AudioManager.MODE_IN_COMMUNICATION);
        sendThread = new Thread(this::sendLoop, "rtp-send");
        recvThread = new Thread(this::recvLoop, "rtp-recv");
        sendThread.start();
        recvThread.start();
    }

    void stop() {
        running = false;
        try { socket.close(); } catch (Exception ignored) {}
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
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            am.setMode(AudioManager.MODE_NORMAL);
            am.setSpeakerphoneOn(false);
        }
    }

    private void sendLoop() {
        if (pcmSource != null) {
            sendLoopFromQueue();
            return;
        }
        int minBuf = AudioRecord.getMinBufferSize(8000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        try {
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    8000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, 3200));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) return;
            recorder.startRecording();
        } catch (SecurityException e) {
            return; // no mic permission: call stays up, peer hears nothing
        }
        byte[] pcm = new byte[320];
        byte[] packet = new byte[12 + 160];
        int seq = new Random().nextInt(60000);
        long timestamp = new Random().nextInt(1000000);
        boolean first = true;
        while (running) {
            int read = recorder.read(pcm, 0, pcm.length);
            if (read <= 0) {
                if (!running) break;
                continue;
            }
            packet[0] = (byte) 0x80;
            packet[1] = (byte) (first ? 0x80 : 0x00); // PT 0 = PCMU, marker on first
            first = false;
            packet[2] = (byte) (seq >> 8);
            packet[3] = (byte) seq;
            packet[4] = (byte) (timestamp >> 24);
            packet[5] = (byte) (timestamp >> 16);
            packet[6] = (byte) (timestamp >> 8);
            packet[7] = (byte) timestamp;
            packet[8] = (byte) (ssrc >> 24);
            packet[9] = (byte) (ssrc >> 16);
            packet[10] = (byte) (ssrc >> 8);
            packet[11] = (byte) ssrc;
            for (int i = 0; i < 160; i++) {
                short sample = 0;
                if (!muted && i * 2 + 1 < read) {
                    sample = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
                }
                packet[12 + i] = G711.encodeMuLaw(sample);
            }
            seq = (seq + 1) & 0xFFFF;
            timestamp += 160;
            try {
                socket.send(new DatagramPacket(packet, packet.length, remoteIp, remotePort));
            } catch (Exception e) {
                if (!running) break;
            }
        }
    }

    private void sendLoopFromQueue() {
        byte[] packet = new byte[12 + 160];
        int seq = new Random().nextInt(60000);
        long timestamp = new Random().nextInt(1000000);
        boolean first = true;
        byte[] pending = new byte[0];
        while (running) {
            byte[] pcm = new byte[320];
            int filled = 0;
            if (pending.length > 0) {
                int take = Math.min(pending.length, 320);
                System.arraycopy(pending, 0, pcm, 0, take);
                filled = take;
                byte[] rest = new byte[pending.length - take];
                System.arraycopy(pending, take, rest, 0, rest.length);
                pending = rest;
            }
            while (filled < 320 && running) {
                try {
                    byte[] frame = pcmSource.poll(100,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (frame == null) break;
                    int take = Math.min(frame.length, 320 - filled);
                    System.arraycopy(frame, 0, pcm, filled, take);
                    filled += take;
                    if (take < frame.length) {
                        pending = new byte[frame.length - take];
                        System.arraycopy(frame, take, pending, 0, pending.length);
                    }
                } catch (InterruptedException e) {
                    return;
                }
            }
            packet[0] = (byte) 0x80;
            packet[1] = (byte) (first ? 0x80 : 0x00);
            first = false;
            packet[2] = (byte) (seq >> 8);
            packet[3] = (byte) seq;
            packet[4] = (byte) (timestamp >> 24);
            packet[5] = (byte) (timestamp >> 16);
            packet[6] = (byte) (timestamp >> 8);
            packet[7] = (byte) timestamp;
            packet[8] = (byte) (ssrc >> 24);
            packet[9] = (byte) (ssrc >> 16);
            packet[10] = (byte) (ssrc >> 8);
            packet[11] = (byte) ssrc;
            for (int i = 0; i < 160; i++) {
                short sample = 0;
                if (!muted && i * 2 + 1 < filled) {
                    sample = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
                }
                packet[12 + i] = G711.encodeMuLaw(sample);
            }
            seq = (seq + 1) & 0xFFFF;
            timestamp += 160;
            try {
                socket.send(new DatagramPacket(packet, packet.length,
                        remoteIp, remotePort));
            } catch (Exception e) {
                if (!running) break;
            }
            if (filled == 0) {
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
            }
        }
    }

    private void recvLoop() {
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
        byte[] buf = new byte[2048];
        byte[] pcm = new byte[320];
        int lastSeq = -1;
        try {
            socket.setSoTimeout(1000);
        } catch (Exception ignored) {}
        while (running) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(packet);
            } catch (Exception e) {
                continue;
            }
            int len = packet.getLength();
            if (len <= 12) continue;
            lastPacketAt = System.currentTimeMillis();
            int pt = buf[1] & 0x7F;
            if (pt != 0 && pt != 8) continue; // ignore telephone-event etc.
            int seq = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
            if (lastSeq >= 0) {
                int diff = (seq - lastSeq) & 0xFFFF;
                if (diff == 0 || diff > 0x8000) continue; // duplicate / old
            }
            lastSeq = seq;
            int samples = Math.min(len - 12, 160);
            for (int i = 0; i < samples; i++) {
                short s = (pt == 0) ? G711.decodeMuLaw(buf[12 + i])
                        : G711.decodeALaw(buf[12 + i]);
                pcm[i * 2] = (byte) s;
                pcm[i * 2 + 1] = (byte) (s >> 8);
            }
            if (pcmSink != null) {
                byte[] frame = new byte[samples * 2];
                System.arraycopy(pcm, 0, frame, 0, frame.length);
                pcmSink.onPcm(frame);
            } else if (player != null) {
                player.write(pcm, 0, samples * 2);
            }
        }
    }
}
