package com.hmdp.mq.event;

import java.security.SecureRandom;

/**
 * ULID 生成器：48 位毫秒时间戳 + 80 位随机数，Crockford Base32 编码为 26 字符。
 *
 * 选择 ULID 而不是 UUID：
 * - 全局唯一且可按时间排序，便于日志与消息检索；
 * - 字符串长度固定 26，可作为 VARCHAR(32) 主键；
 * - 同一毫秒内自增，避免高频生成时随机部分碰撞。
 *
 * 说明：不引入第三方依赖，便于 Java 8 目标与离线编译。
 */
public final class Ulid {

    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private static long lastTimestamp = -1L;
    private static final byte[] lastRandom = new byte[10];

    private Ulid() {
    }

    public static synchronized String next() {
        long now = System.currentTimeMillis();
        if (now == lastTimestamp) {
            if (!incrementRandom()) {
                // 同一毫秒内 80 位随机数耗尽（几乎不可能），等到下一毫秒
                while (now <= lastTimestamp) {
                    now = System.currentTimeMillis();
                }
                lastTimestamp = now;
                RANDOM.nextBytes(lastRandom);
            }
        } else {
            lastTimestamp = now;
            RANDOM.nextBytes(lastRandom);
        }
        return encodeTime(now) + encodeRandom(lastRandom);
    }

    /** 从 ULID 中解析毫秒时间戳，便于排查与单测。 */
    public static long timestamp(String ulid) {
        if (ulid == null || ulid.length() != 26) {
            throw new IllegalArgumentException("非法 ULID：" + ulid);
        }
        long value = 0L;
        for (int i = 0; i < 10; i++) {
            value = (value << 5) | decode(ulid.charAt(i));
        }
        return value;
    }

    private static String encodeTime(long time) {
        char[] chars = new char[10];
        for (int i = 9; i >= 0; i--) {
            chars[i] = ALPHABET[(int) (time & 0x1F)];
            time >>>= 5;
        }
        return new String(chars);
    }

    private static String encodeRandom(byte[] random) {
        StringBuilder sb = new StringBuilder(16);
        int buffer = 0;
        int bits = 0;
        for (byte b : random) {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;
            while (bits >= 5) {
                sb.append(ALPHABET[(buffer >> (bits - 5)) & 0x1F]);
                bits -= 5;
            }
        }
        return sb.toString();
    }

    private static boolean incrementRandom() {
        for (int i = lastRandom.length - 1; i >= 0; i--) {
            if ((lastRandom[i] & 0xFF) != 0xFF) {
                lastRandom[i]++;
                return true;
            }
            lastRandom[i] = 0;
        }
        return false;
    }

    private static int decode(char c) {
        int index = -1;
        for (int i = 0; i < ALPHABET.length; i++) {
            if (ALPHABET[i] == c) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            throw new IllegalArgumentException("非法 ULID 字符：" + c);
        }
        return index;
    }
}
