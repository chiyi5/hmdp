package com.hmdp.config;

import com.hmdp.utils.PemKeyLoader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * 委托令牌专用 RS256 密钥对（M3-01）。
 *
 * 与用户 access token 的 JwtConfig 分离：即使用户令牌密钥泄露，
 * 攻击者也无法伪造委托令牌；反之亦然。
 */
@Configuration
public class AgentDelegationConfig {

    @Value("${hmdp.agent.delegation.private-key-path}")
    private String privateKeyPath;

    @Value("${hmdp.agent.delegation.public-key-path}")
    private String publicKeyPath;

    @Bean(name = "agentDelegationKeyPair")
    public KeyPair agentDelegationKeyPair() throws Exception {
        byte[] privateDer = PemKeyLoader.readDer(privateKeyPath, "委托令牌私钥",
                "AGENT_DELEGATION_PRIVATE_KEY_PATH");
        byte[] publicDer = PemKeyLoader.readDer(publicKeyPath, "委托令牌公钥",
                "AGENT_DELEGATION_PUBLIC_KEY_PATH");
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        try {
            PrivateKey privateKey = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(privateDer));
            PublicKey publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(publicDer));
            return new KeyPair(publicKey, privateKey);
        } catch (Exception e) {
            throw new IllegalStateException("委托令牌密钥格式非法（需要 PKCS#8 私钥 / X.509 公钥的 Base64）", e);
        }
    }
}
