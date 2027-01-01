package com.localsip.app;

import android.content.ComponentName;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.InCallService;
import android.telecom.Call;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.content.Intent;

import java.util.Arrays;

/**
 * Telecom integration for the "system dialer" variant: registers a
 * self-managed PhoneAccount so LocalSIP calls go through Android Telecom
 * (system call management, Bluetooth headset buttons, audio routing),
 * while media/signalling stay on the built-in SIP stack.
 */
final class TelecomBridge {
    interface Listener {
        void onAnswer();
        void onReject();
        void onDisconnect();
        void onLog(String line);
    }

    static volatile Listener listener;
    static volatile Connection current;

    private TelecomBridge() {}

    static PhoneAccountHandle handle(Context context) {
        return new PhoneAccountHandle(
                new ComponentName(context, LocalConnectionService.class),
                "localsip");
    }

    static String registerAccount(Context context) {
        try {
            TelecomManager tm = (TelecomManager) context.getSystemService(
                    Context.TELECOM_SERVICE);
            if (tm == null) return "Telecom 服务不存在";
            PhoneAccount account = PhoneAccount.builder(
                            handle(context), "LocalSIP")
                    .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                    .setSupportedUriSchemes(Arrays.asList("tel", "sip"))
                    .build();
            tm.registerPhoneAccount(account);
            return "通话账号已注册（LocalSIP）";
        } catch (Exception e) {
            return "注册通话账号失败: " + e;
        }
    }

    static void reportIncoming(Context context, String fromName) {
        try {
            TelecomManager tm = (TelecomManager) context.getSystemService(
                    Context.TELECOM_SERVICE);
            if (tm == null) return;
            Bundle extras = new Bundle();
            extras.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,
                    Uri.fromParts("sip", fromName, null));
            Bundle callExtras = new Bundle();
            callExtras.putString("name", fromName);
            extras.putBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS,
                    callExtras);
            tm.addNewIncomingCall(handle(context), extras);
        } catch (Exception e) {
            if (listener != null) listener.onLog("Telecom来电上报失败: " + e);
        }
    }

    static void reportOutgoing(Context context, String targetName) {
        try {
            TelecomManager tm = (TelecomManager) context.getSystemService(
                    Context.TELECOM_SERVICE);
            if (tm == null) return;
            Bundle extras = new Bundle();
            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE,
                    handle(context));
            Bundle callExtras = new Bundle();
            callExtras.putString("name", targetName);
            extras.putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS,
                    callExtras);
            tm.placeCall(Uri.fromParts("sip", targetName, null), extras);
        } catch (Exception e) {
            if (listener != null) listener.onLog("Telecom呼出上报失败: " + e);
        }
    }

    static void setActive() {
        try {
            if (current != null) current.setActive();
        } catch (Exception ignored) {}
    }

    static void setDisconnected(String reason) {
        try {
            if (current != null) {
                current.setDisconnected(new DisconnectCause(
                        DisconnectCause.LOCAL, reason));
                current.destroy();
                current = null;
            }
        } catch (Exception ignored) {}
    }

    static final class LocalConnection extends Connection {
        @Override
        public void onAnswer() {
            setActive();
            if (listener != null) listener.onAnswer();
        }

        @Override
        public void onReject() {
            setDisconnected(new DisconnectCause(DisconnectCause.REJECTED));
            destroy();
            if (current == this) current = null;
            if (listener != null) listener.onReject();
        }

        @Override
        public void onDisconnect() {
            setDisconnected(new DisconnectCause(DisconnectCause.LOCAL));
            destroy();
            if (current == this) current = null;
            if (listener != null) listener.onDisconnect();
        }

        @Override
        public void onShowIncomingCallUi() {
            if (listener != null) {
                listener.onLog("Telecom要求显示来电界面");
            }
        }
    }

    public static final class LocalConnectionService
            extends ConnectionService {
        @Override
        public Connection onCreateIncomingConnection(
                PhoneAccountHandle account, ConnectionRequest request) {
            LocalConnection connection = new LocalConnection();
            connection.setAddress(request.getAddress(),
                    android.telecom.TelecomManager.PRESENTATION_ALLOWED);
            String name = request.getExtras() != null
                    ? request.getExtras().getString("name", "") : "";
            connection.setCallerDisplayName(name,
                    android.telecom.TelecomManager.PRESENTATION_ALLOWED);
            connection.setConnectionProperties(
                    Connection.PROPERTY_SELF_MANAGED);
            connection.setRinging();
            current = connection;
            return connection;
        }

        @Override
        public Connection onCreateOutgoingConnection(
                PhoneAccountHandle account, ConnectionRequest request) {
            LocalConnection connection = new LocalConnection();
            connection.setAddress(request.getAddress(),
                    android.telecom.TelecomManager.PRESENTATION_ALLOWED);
            String name = request.getExtras() != null
                    ? request.getExtras().getString("name", "") : "";
            connection.setCallerDisplayName(name,
                    android.telecom.TelecomManager.PRESENTATION_ALLOWED);
            connection.setConnectionProperties(
                    Connection.PROPERTY_SELF_MANAGED);
            connection.setDialing();
            current = connection;
            return connection;
        }
    }

    public static final class LocalInCallService extends InCallService {
        @Override
        public void onCallAdded(Call call) {
            super.onCallAdded(call);
            try {
                Intent intent = new Intent(this, MainActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(intent);
            } catch (Exception ignored) {}
        }
    }
}
