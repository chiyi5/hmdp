package com.hmdp.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * JWT RS256 非对称签名配置。
 *
 * 密钥不再随仓库分发，默认读取 ${user.home}/.hmdp/keys 下的两个文件，
 * 可用 JWT_PRIVATE_KEY_PATH / JWT_PUBLIC_KEY_PATH 覆盖。
 * 文件缺失时给出可执行的修复提示，而不是 NPE。
 */
@Configuration
public class JwtConfig {

    @Value("${hmdp.jwt.private-key-path}")
    private String privateKeyPath;

    @Value("${hmdp.jwt.public-key-path}")
    private String publicKeyPath;

    @Bean
    public KeyPair jwtKeyPair() throws Exception {
        byte[] privateDer = readKey(privateKeyPath, "JWT 私钥");
        byte[] publicDer = readKey(publicKeyPath, "JWT 公钥");
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        try {
            PrivateKey privateKey = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(privateDer));
            PublicKey publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(publicDer));
            return new KeyPair(publicKey, privateKey);
        } catch (Exception e) {
            throw new IllegalStateException("JWT 密钥格式非法（需要 PKCS#8 私钥 / X.509 公钥的 Base64）", e);
        }
    }

    private byte[] readKey(String path, String what) {
        File file = new File(path);
        if (!file.isFile()) {
            throw new IllegalStateException(what + "不存在：" + file.getAbsolutePath()
                    + "。请先执行 scripts/init-env.ps1 生成密钥，或设置 "
                    + ("JWT 私钥".equals(what) ? "JWT_PRIVATE_KEY_PATH" : "JWT_PUBLIC_KEY_PATH"));
        }
        try {
            String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            // 兼容带 PEM 头尾的格式：去掉 -----BEGIN/END----- 行后按 MIME Base64 解码
            String base64 = content.replaceAll("-----[^-]+-----", "");
            return Base64.getMimeDecoder().decode(base64);
        } catch (IOException e) {
            throw new IllegalStateException("读取" + what + "失败：" + file.getAbsolutePath(), e);
        }
    }
}
