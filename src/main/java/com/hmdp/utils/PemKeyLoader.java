package com.hmdp.utils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;

/**
 * 从 PEM/Base64 文件读取 DER 字节。
 *
 * 兼容带 -----BEGIN/END----- 的 PEM 与纯 Base64（64 列换行）两种格式。
 */
public final class PemKeyLoader {

    private PemKeyLoader() {
    }

    public static byte[] readDer(String path, String what, String envHint) {
        File file = new File(path);
        if (!file.isFile()) {
            throw new IllegalStateException(what + "不存在：" + file.getAbsolutePath()
                    + "。请先执行 scripts/init-env.ps1 生成密钥，或设置 " + envHint);
        }
        try {
            String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            String base64 = content.replaceAll("-----[^-]+-----", "");
            return Base64.getMimeDecoder().decode(base64);
        } catch (IOException e) {
            throw new IllegalStateException("读取" + what + "失败：" + file.getAbsolutePath(), e);
        }
    }
}
