package com.hmdp.tools;

import java.sql.Connection;
import java.sql.DriverManager;

/**
 * 启动前数据库连通性预检。
 * 读取 DB_URL / DB_USER / DB_PASSWORD 环境变量，连接失败时打印原因并以 1 退出，
 * 避免 Spring Boot 启动到 Hikari 初始化才暴露密码错误。
 *
 * 用法：java -cp target\classes;<deps> com.hmdp.tools.DbPing
 */
public final class DbPing {

    private static final String DEFAULT_URL =
            "jdbc:mysql://127.0.0.1:3306/hmpd?useSSL=false&serverTimezone=UTC"
                    + "&allowPublicKeyRetrieval=true&characterEncoding=utf8";

    public static void main(String[] args) {
        String url = envOrDefault("DB_URL", DEFAULT_URL);
        String user = envOrDefault("DB_USER", "root");
        String password = System.getenv("DB_PASSWORD");
        if (password == null) {
            password = "";
        }

        try {
            Class.forName("com.mysql.jdbc.Driver");
            DriverManager.setLoginTimeout(3);
            try (Connection connection = DriverManager.getConnection(url, user, password)) {
                System.out.println("[DbPing] MySQL 连接成功：" + connection.getMetaData().getURL());
            }
        } catch (Exception e) {
            System.err.println("[DbPing] MySQL 连接失败：" + e.getMessage());
            System.err.println("[DbPing] 当前用户：" + user + "，地址：" + url);
            System.err.println("[DbPing] 请确认 DB_PASSWORD 是否正确（本地配置：%USERPROFILE%\\.hmdp\\hmdp.env）");
            System.exit(1);
        }
    }

    private static String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.trim().isEmpty() ? fallback : value;
    }
}
