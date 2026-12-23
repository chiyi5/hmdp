package com.hmdp.agent.bff;

import cn.hutool.crypto.digest.HMac;
import cn.hutool.crypto.digest.HmacAlgorithm;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Java → Python 内网请求签名（M3-08）。
 *
 * 目的：内网不等于可信。即使端口被错误暴露，攻击者没有共享密钥也无法构造请求；
 * 时间戳 + nonce 让 Python 侧可以拒绝重放（M4-02 实现同算法）。
 *
 * 算法：
 *   payload = METHOD \n PATH \n timestamp \n nonce \n sha256Hex(body)
 *   signature = HMAC-SHA256(secret, payload)
 */
public final class InternalHmacSigner {

    public static final String HEADER_TIMESTAMP = "X-Internal-Timestamp";
    public static final String HEADER_NONCE = "X-Internal-Nonce";
    public static final String HEADER_SIGNATURE = "X-Internal-Signature";

    private static final SecureRandom RANDOM = new SecureRandom();

    private InternalHmacSigner() {
    }

    public static Map<String, String> sign(String secret, String method, String path, String body) {
        if (secret == null || secret.trim().isEmpty()) {
            throw new AgentCallException("AGENT_UNAVAILABLE", 503, false,
                    "AGENT_INTERNAL_TOKEN 未配置，无法调用 Python Agent");
        }
        long timestamp = System.currentTimeMillis() / 1000;
        byte[] nonceBytes = new byte[16];
        RANDOM.nextBytes(nonceBytes);
        String nonce = toHex(nonceBytes);
        String signature = signature(secret, method, path, timestamp, nonce, body);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HEADER_TIMESTAMP, String.valueOf(timestamp));
        headers.put(HEADER_NONCE, nonce);
        headers.put(HEADER_SIGNATURE, signature);
        return headers;
    }

    public static String signature(String secret, String method, String path,
                                   long timestamp, String nonce, String body) {
        String bodyHash = sha256Hex(body == null ? "" : body);
        String payload = method.toUpperCase() + "\n" + path + "\n" + timestamp + "\n" + nonce + "\n" + bodyHash;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            // 兜底：Hutool 的 HMAC 实现，避免因为 JCE 环境差异导致调用失败
            HMac hmac = new HMac(HmacAlgorithm.HmacSHA256, secret.getBytes(StandardCharsets.UTF_8));
            return hmac.digestHex(payload);
        }
    }

    public static String sha256Hex(String body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(Character.forDigit((value >> 4) & 0xF, 16));
            builder.append(Character.forDigit(value & 0xF, 16));
        }
        return builder.toString();
    }
}
