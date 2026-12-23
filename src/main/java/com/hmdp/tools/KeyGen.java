package com.hmdp.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

/**
 * 生成 RS256 密钥对到仓库之外的目录。
 * 用法：java -cp target\classes com.hmdp.tools.KeyGen [目标目录] [jwt|agent|all]
 * 默认目录：%USERPROFILE%\.hmdp\keys；默认生成 jwt 与 agent 两套密钥。
 *
 * - jwt_private.pem / jwt_public.pem：用户 access token（M0）
 * - agent_delegation_private.pem / agent_delegation_public.pem：委托令牌（M3）
 */
public final class KeyGen {

    private static final String JWT_PRIVATE_FILE = "jwt_private.pem";
    private static final String JWT_PUBLIC_FILE = "jwt_public.pem";
    private static final String AGENT_PRIVATE_FILE = "agent_delegation_private.pem";
    private static final String AGENT_PUBLIC_FILE = "agent_delegation_public.pem";

    public static void main(String[] args) throws Exception {
        Path dir = args.length > 0
                ? Paths.get(args[0])
                : Paths.get(System.getProperty("user.home"), ".hmdp", "keys");
        String scope = args.length > 1 ? args[1] : "all";
        Files.createDirectories(dir);

        if ("jwt".equalsIgnoreCase(scope) || "all".equalsIgnoreCase(scope)) {
            generateIfAbsent(dir, JWT_PRIVATE_FILE, JWT_PUBLIC_FILE);
        }
        if ("agent".equalsIgnoreCase(scope) || "all".equalsIgnoreCase(scope)) {
            generateIfAbsent(dir, AGENT_PRIVATE_FILE, AGENT_PUBLIC_FILE);
        }
    }

    private static void generateIfAbsent(Path dir, String privateFile, String publicFile) throws Exception {
        Path privatePath = dir.resolve(privateFile);
        Path publicPath = dir.resolve(publicFile);
        if (Files.isRegularFile(privatePath) && Files.isRegularFile(publicPath)) {
            System.out.println("[KeyGen] 已存在，跳过：" + privatePath.toAbsolutePath());
            return;
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();

        writeBase64(privatePath, keyPair.getPrivate().getEncoded());
        writeBase64(publicPath, keyPair.getPublic().getEncoded());
        System.out.println("[KeyGen] 已生成：" + privatePath.toAbsolutePath());
        System.out.println("[KeyGen] 已生成：" + publicPath.toAbsolutePath());
    }

    private static void writeBase64(Path path, byte[] der) throws IOException {
        String base64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        Files.write(path, base64.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }
}
