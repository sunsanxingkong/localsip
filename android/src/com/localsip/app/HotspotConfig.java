package com.localsip.app;

import java.nio.charset.StandardCharsets;

/** Explicit hotspot settings; a null passphrase means an intentionally open AP. */
final class HotspotConfig {
    final String ssid;
    final String password;

    HotspotConfig(String ssid, boolean protectedNetwork, String password) {
        if (ssid.trim().isEmpty() || ssid.getBytes(StandardCharsets.UTF_8).length > 32
                || !StandardCharsets.UTF_8.newEncoder().canEncode(ssid)
                || ssid.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Wi-Fi 名称须为 1–32 个 UTF-8 字节，不能全为空格或含控制字符");
        }
        if (protectedNetwork && !password.matches("[ -~]{8,63}")) {
            throw new IllegalArgumentException("WPA2 密码须为 8–63 位英文、数字、空格或半角符号");
        }
        this.ssid = ssid;
        this.password = protectedNetwork ? password : null;
    }

    boolean matches(String actualSsid, String actualPassword, boolean open) {
        return ssid.equals(actualSsid) && (password == null
                ? open : !open && password.equals(actualPassword));
    }
}
