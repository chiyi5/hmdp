package com.hmdp.support;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * M0-10 测试基座：需要 Docker 的集成测试统一继承本类。
 *
 * 默认不启动容器（RUN_IT 不为 true 时整个类被跳过），
 * 本地执行：$env:RUN_IT="true"; mvn test -Dtest=*IT
 *
 * MySQL 固定 5.7，与现有 mysql-connector-java 5.1.47 保持兼容。
 */
@Testcontainers
@EnabledIfEnvironmentVariable(named = "RUN_IT", matches = "true")
public abstract class IntegrationTestBase {

    @Container
    protected static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:5.7"))
            .withDatabaseName("hmpd")
            .withUsername("test")
            .withPassword("test");

    @Container
    protected static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    protected static String mysqlJdbcUrl() {
        return MYSQL.getJdbcUrl() + "?useSSL=false&serverTimezone=UTC&characterEncoding=utf8";
    }

    protected static String redisHost() {
        return REDIS.getHost();
    }

    protected static int redisPort() {
        return REDIS.getMappedPort(6379);
    }
}
