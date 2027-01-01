package com.localsip.app;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.sip.SipAudioCall;
import android.net.sip.SipManager;
import android.net.sip.SipProfile;
import android.net.sip.SipRegistrationListener;
import android.os.Build;

/**
 * Uses the Android system SIP stack (android.net.sip.SipManager) instead of
 * the built-in stack. This is the same stack the old system dialer used for
 * "Internet calling" accounts. Many OEMs removed VoIP support and the API
 * is deprecated since Android 12, so availability is checked at runtime and
 * the app falls back to its own stack when the system one is missing.
 */
@SuppressWarnings("deprecation")
final class SystemSipClient {
    interface Listener {
        void onStatus(String detail);
        void onIncoming(String fromExt);
        void onCallState(String state, String detail);
        void onLog(String line);
    }

    private static final String ACTION_INCOMING =
            "com.localsip.app.INCOMING_SYSTEM_SIP";

    private final Context context;
    private final Listener listener;
    private SipManager manager;
    private SipProfile profile;
    private SipAudioCall call;
    private String serverHost = "";
    private boolean receiverRegistered;
    private volatile boolean serviceDead;
    private volatile boolean registered;

    boolean isServiceDead() { return serviceDead; }
    boolean isRegistered() { return registered; }

    private final BroadcastReceiver incomingReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (manager == null || !SipManager.isIncomingCallIntent(intent)) {
                return;
            }
            try {
                call = manager.takeAudioCall(intent, callListener);
                String from = "";
                if (call != null && call.getPeerProfile() != null) {
                    from = call.getPeerProfile().getUserName();
                }
                listener.onLog("系统SIP来电 " + from);
                listener.onIncoming(from == null ? "" : from);
            } catch (Exception e) {
                listener.onLog("系统SIP接来电失败: " + e);
            }
        }
    };

    private final SipAudioCall.Listener callListener =
            new SipAudioCall.Listener() {
                @Override
                public void onCalling(SipAudioCall c) {
                    listener.onCallState("CALLING", "系统SIP呼叫中 …");
                }

                @Override
                public void onRingingBack(SipAudioCall c) {
                    listener.onCallState("CALLING", "对方振铃中 …");
                }

                @Override
                public void onRinging(SipAudioCall c, SipProfile caller) {
                    listener.onLog("系统SIP振铃");
                }

                @Override
                public void onCallEstablished(SipAudioCall c) {
                    call = c;
                    try {
                        c.startAudio();
                        c.setSpeakerMode(false);
                    } catch (Exception ignored) {}
                    listener.onCallState("IN_CALL", "通话中（系统SIP）");
                }

                @Override
                public void onCallEnded(SipAudioCall c) {
                    call = null;
                    listener.onCallState("IDLE", "通话结束（系统SIP）");
                }

                @Override
                public void onCallBusy(SipAudioCall c) {
                    call = null;
                    listener.onCallState("IDLE", "对方忙（系统SIP）");
                }

                @Override
                public void onError(SipAudioCall c, int code, String message) {
                    call = null;
                    listener.onCallState("IDLE",
                            "系统SIP错误 " + code + " " + message);
                }
            };

    SystemSipClient(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    static boolean isSupported(Context context) {
        try {
            return SipManager.isApiSupported(context)
                    && SipManager.isVoipSupported(context);
        } catch (Exception e) {
            return false;
        }
    }

    synchronized void register(String server, int port, String ext,
                               String password) {
        if (serviceDead) {
            listener.onStatus("系统SIP服务已死（厂商移除），请用直连/自研栈");
            return;
        }
        if (!isSupported(context)) {
            listener.onStatus("此手机系统SIP不可用（厂商已移除），请用直连/自研栈");
            listener.onLog("SipManager.isVoipSupported=false");
            return;
        }
        new Thread(() -> {
            try {
                if (manager == null) manager = SipManager.newInstance(context);
                if (manager == null) {
                    listener.onStatus("系统SIP服务不存在");
                    return;
                }
                if (!receiverRegistered) {
                    IntentFilter filter = new IntentFilter(ACTION_INCOMING);
                    if (Build.VERSION.SDK_INT >= 33) {
                        context.registerReceiver(incomingReceiver, filter,
                                Context.RECEIVER_EXPORTED);
                    } else {
                        context.registerReceiver(incomingReceiver, filter);
                    }
                    receiverRegistered = true;
                }
                serverHost = server;
                SipProfile.Builder builder = new SipProfile.Builder(ext, server);
                builder.setPassword(password);
                builder.setPort(port);
                builder.setProtocol("UDP");
                builder.setOutboundProxy(server);
                builder.setDisplayName(ext);
                builder.setAutoRegistration(true);
                builder.setSendKeepAlive(true);
                profile = builder.build();
                Intent intent = new Intent(ACTION_INCOMING);
                PendingIntent pending = PendingIntent.getBroadcast(
                        context, 0, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT
                                | PendingIntent.FLAG_IMMUTABLE);
                manager.open(profile, pending, new SipRegistrationListener() {
                    @Override
                    public void onRegistering(String localProfileUri) {
                        listener.onStatus("系统SIP注册中 …");
                    }

                    @Override
                    public void onRegistrationDone(String localProfileUri,
                                                   long expiryTime) {
                        registered = true;
                        listener.onStatus("系统SIP已注册 " + localProfileUri);
                        listener.onLog("系统SIP注册成功");
                    }

                    @Override
                    public void onRegistrationFailed(String localProfileUri,
                                                     int errorCode,
                                                     String errorMessage) {
                        listener.onStatus("系统SIP注册失败 " + errorCode
                                + " " + errorMessage);
                    }
                });
            } catch (Exception e) {
                if (String.valueOf(e).contains("SipService is dead")) {
                    serviceDead = true;
                    registered = false;
                    listener.onStatus(
                            "系统SIP服务已死（厂商移除），请用直连/自研栈");
                    listener.onLog("system sip service dead");
                } else {
                    listener.onStatus("系统SIP注册失败: " + e);
                    listener.onLog("system sip register error: " + e);
                }
            }
        }, "system-sip-register").start();
    }

    synchronized void call(String targetExt) {
        if (serviceDead) {
            listener.onCallState("IDLE",
                    "系统SIP服务已死（厂商移除），请用直连/自研栈");
            return;
        }
        if (manager == null || profile == null || !registered) {
            listener.onCallState("IDLE", "先点「系统SIP注册」成功后再拨打");
            return;
        }
        new Thread(() -> {
            try {
                String peerUri = "sip:" + targetExt + "@" + serverHost;
                call = manager.makeAudioCall(profile.getUriString(), peerUri,
                        callListener, 30);
                listener.onLog("系统SIP拨打 " + peerUri);
            } catch (Exception e) {
                if (String.valueOf(e).contains("SipService is dead")) {
                    serviceDead = true;
                    registered = false;
                    listener.onCallState("IDLE",
                            "系统SIP服务已死（厂商移除），请用直连/自研栈");
                } else {
                    listener.onCallState("IDLE", "系统SIP拨打失败: " + e);
                }
            }
        }, "system-sip-call").start();
    }

    synchronized void answer() {
        try {
            if (call != null) {
                call.answerCall(30);
            }
        } catch (Exception e) {
            listener.onLog("系统SIP接听失败: " + e);
            hangup();
            listener.onCallState("IDLE", "系统 SIP 接听失败");
        }
    }

    synchronized void hangup() {
        try {
            if (call != null) call.endCall();
        } catch (Exception ignored) {}
        call = null;
    }

    synchronized void setSpeaker(boolean on) {
        try {
            if (call != null) call.setSpeakerMode(on);
        } catch (Exception ignored) {}
    }

    synchronized void toggleMute() {
        try {
            if (call != null) call.toggleMute();
        } catch (Exception ignored) {}
    }

    boolean isInCall() {
        return call != null;
    }
}
