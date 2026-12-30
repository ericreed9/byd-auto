package com.hubery.byd.auto.bridge;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 主 App 与 shell 桥接进程（app_process）之间共享的文本协议常量与编解码工具。
 *
 * 协议为按行分隔的 ASCII 文本，命令格式为：
 *   HELLO &lt;token&gt;
 *   DEVICE &lt;id&gt; &lt;className&gt;
 *   CALL &lt;id&gt; &lt;className&gt; &lt;method&gt; &lt;argc&gt; [arg...]
 *   VOID &lt;id&gt; &lt;className&gt; &lt;method&gt;
 *   VOIDARGS &lt;id&gt; &lt;className&gt; &lt;method&gt; &lt;argc&gt; &lt;tailObject:0|1&gt; [arg...]
 *   OBJ &lt;id&gt; &lt;className&gt; &lt;method&gt;
 *   LISTEN &lt;id&gt; &lt;className&gt;
 *   STATUS &lt;id&gt;
 * 响应格式：R &lt;id&gt; OK [payload] / R &lt;id&gt; ERR &lt;base64(message)&gt;
 * 事件推送：EVENT &lt;base64(className)&gt; &lt;deviceType&gt; &lt;eventType&gt; &lt;value&gt; &lt;doubleBits&gt; &lt;base64(buf)|-&gt;
 *
 * 所有任意字符串均使用 Base64（无换行）承载，避免空格、中文或换行破坏行协议。
 */
public final class BridgeProtocol {
    private BridgeProtocol() {}

    public static final int DEFAULT_PORT = 29841;
    public static final String MAIN_CLASS = "com.hubery.byd.auto.bridge.BridgeMain";
    public static final String HOST = "127.0.0.1";
    public static final String HELLO_OK = "HELLO_OK";
    public static final String HELLO_PREFIX = "HELLO ";
    public static final int PROTOCOL_VERSION = 1;

    public static String b64(String text) {
        if (text == null) return "";
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String unb64(String encoded) {
        if (encoded == null || encoded.isEmpty()) return "";
        try {
            return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    public static String b64Bytes(byte[] data) {
        if (data == null) return "-";
        return Base64.getEncoder().encodeToString(data);
    }

    public static byte[] unb64Bytes(String encoded) {
        if (encoded == null || encoded.isEmpty() || "-".equals(encoded)) return null;
        try {
            return Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static int parseInt(String text, int fallback) {
        if (text == null) return fallback;
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static long parseLong(String text, long fallback) {
        if (text == null) return fallback;
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
