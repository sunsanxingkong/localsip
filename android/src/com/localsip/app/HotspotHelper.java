package com.localsip.app;

import android.content.Context;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiSsid;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.nio.charset.StandardCharsets;

/** LocalOnlyHotspot wrapper (no root needed, Android 8+). */
final class HotspotHelper {
    interface Listener {
        void onStarted(String ssid, String password, boolean open);
        void onStopped();
        void onFailed(String reason);
    }

    private final Context context;
    private final Listener listener;
    private WifiManager.LocalOnlyHotspotReservation reservation;
    private boolean stopped;

    HotspotHelper(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    static boolean supportsCustom() {
        // startLocalOnlyHotspotWithConfiguration exists in 36.0, but both
        // SSID and passphrase builder methods became public in 36.1.
        return Build.VERSION.SDK_INT >= 36
                && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1;
    }

    /** One instance per request. All callbacks are delivered on the UI thread. */
    void start(HotspotConfig custom) {
        WifiManager wifi = (WifiManager) context.getSystemService(
                Context.WIFI_SERVICE);
        if (wifi == null) {
            listener.onFailed("无法使用 Wi-Fi 服务");
            return;
        }
        WifiManager.LocalOnlyHotspotCallback callback = new WifiManager.LocalOnlyHotspotCallback() {
            @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation res) {
                if (stopped) {
                    res.close(); // Cancelled or activity destroyed while waiting.
                    return;
                }
                reservation = res;
                String ssid = null, password = null;
                boolean open = false;
                try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        SoftApConfiguration cfg = res.getSoftApConfiguration();
                        ssid = cfg.getSsid();
                        password = cfg.getPassphrase();
                        open = cfg.getSecurityType() == SoftApConfiguration.SECURITY_TYPE_OPEN;
                    } else {
                        android.net.wifi.WifiConfiguration cfg = res.getWifiConfiguration();
                        if (cfg != null) {
                            ssid = cfg.SSID;
                            password = cfg.preSharedKey;
                            open = cfg.allowedKeyManagement.get(
                                    android.net.wifi.WifiConfiguration.KeyMgmt.NONE);
                        }
                    }
                } catch (RuntimeException ignored) {
                    // Never substitute the requested settings for unreadable actual values.
                }
                listener.onStarted(ssid, password, open);
            }

            @Override public void onStopped() {
                reservation = null;
                if (!stopped) listener.onStopped();
            }

            @Override public void onFailed(int reason) {
                if (stopped) return;
                switch (reason) {
                    case ERROR_NO_CHANNEL: listener.onFailed("没有可用 Wi-Fi 信道"); break;
                    case ERROR_INCOMPATIBLE_MODE: listener.onFailed("与当前 Wi-Fi 或系统热点冲突"); break;
                    case ERROR_TETHERING_DISALLOWED: listener.onFailed("系统策略不允许开热点"); break;
                    default: listener.onFailed("系统无法开启热点（错误 " + reason + "）");
                }
            }
        };
        try {
            if (custom == null) {
                wifi.startLocalOnlyHotspot(callback, new Handler(Looper.getMainLooper()));
            } else if (supportsCustom()) {
                CustomApi.start(wifi, context, custom, callback);
            } else {
                listener.onFailed("此系统需在系统设置中自定义热点");
            }
        } catch (SecurityException e) {
            listener.onFailed(Build.VERSION.SDK_INT >= 33 ? "请检查附近设备权限及系统限制"
                    : "请允许精确定位并开启系统定位服务");
        } catch (RuntimeException | LinkageError e) {
            listener.onFailed("系统未能开启热点：" + e.getClass().getSimpleName());
        }
    }

    private static final class CustomApi {
        static void start(WifiManager wifi, Context context, HotspotConfig settings,
                          WifiManager.LocalOnlyHotspotCallback callback) {
            // No application-level station limit: leave capacity to Android and the radio.
            SoftApConfiguration config = new SoftApConfiguration.Builder()
                    .setWifiSsid(WifiSsid.fromBytes(settings.ssid.getBytes(StandardCharsets.UTF_8)))
                    .setPassphrase(settings.password, settings.password == null
                            ? SoftApConfiguration.SECURITY_TYPE_OPEN
                            : SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
                    .build();
            wifi.startLocalOnlyHotspotWithConfiguration(config, context.getMainExecutor(), callback);
        }
    }

    void stop() {
        stopped = true;
        if (reservation != null) {
            try { reservation.close(); } catch (Exception ignored) {}
            reservation = null;
        }
    }
}
