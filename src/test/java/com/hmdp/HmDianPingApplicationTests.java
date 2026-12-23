package com.hmdp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 启动上下文冒烟测试。
 * 需要 MySQL、Redis、JWT 密钥与 DB_PASSWORD 已就绪，默认跳过：
 *   $env:RUN_SPRING_CONTEXT="true"; mvn test -Dtest=HmDianPingApplicationTests
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "RUN_SPRING_CONTEXT", matches = "true")
class HmDianPingApplicationTests {

    @Test
    void contextLoads() {
    }
}
