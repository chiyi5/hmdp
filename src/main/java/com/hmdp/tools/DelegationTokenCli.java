package com.hmdp.tools;

import com.hmdp.internal.auth.DelegationTokenCodec;
import com.hmdp.mq.event.Ulid;
import com.hmdp.utils.PemKeyLoader;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

/**
 * 离线签发委托令牌，供 M3 验证脚本使用（生产由 BFF 在线签发）。
 *
 * 用法：
 *   java -cp <classpath> com.hmdp.tools.DelegationTokenCli <keyDir> <userId> <sessionId> <scopes> [ttlSeconds]
 * 示例：
 *   ... DelegationTokenCli %USERPROFILE%\.hmdp\keys 1 s-1 tools:read 300
 *
 * 只读取私钥；issuer/audience 与 application.yaml 默认值一致，可用环境变量覆盖。
 * 输出仅一行 token，便于 PowerShell 捕获。
 */
public final class DelegationTokenCli {

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("用法：DelegationTokenCli <keyDir> <userId> <sessionId> <scopes> [ttlSeconds]");
            System.exit(2);
        }
        Path keyDir = Paths.get(args[0]);
        Long userId = Long.valueOf(args[1]);
        String sessionId = args[2];
        String[] scopes = args[3].split(",");
        long ttl = args.length > 4 ? Long.parseLong(args[4]) : 300L;

        String issuer = env("AGENT_DELEGATION_ISSUER", "hmdp-java");
        String audience = env("AGENT_DELEGATION_AUDIENCE", "hmdp-agent-tools");
        KeyPair keyPair = loadKeyPair(keyDir);
        String token = DelegationTokenCodec.createToken(
                keyPair, issuer, audience, ttl, userId, sessionId, Arrays.asList(scopes), Ulid.next());
        System.out.println(token);
    }

    private static KeyPair loadKeyPair(Path keyDir) throws Exception {
        String privatePath = keyDir.resolve("agent_delegation_private.pem").toString();
        String publicPath = keyDir.resolve("agent_delegation_public.pem").toString();
        byte[] privateDer = PemKeyLoader.readDer(privatePath, "委托令牌私钥", "AGENT_DELEGATION_PRIVATE_KEY_PATH");
        byte[] publicDer = PemKeyLoader.readDer(publicPath, "委托令牌公钥", "AGENT_DELEGATION_PUBLIC_KEY_PATH");
        KeyFactory factory = KeyFactory.getInstance("RSA");
        PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(privateDer));
        PublicKey publicKey = factory.generatePublic(new X509EncodedKeySpec(publicDer));
        return new KeyPair(publicKey, privateKey);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }
}
