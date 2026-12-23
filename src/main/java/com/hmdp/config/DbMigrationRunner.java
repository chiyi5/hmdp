package com.hmdp.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;

import javax.annotation.Resource;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 轻量版本化数据库迁移（M1 引入，M2 扩展）。
 *
 * 规则：
 * - 先建 tb_schema_version，记录已执行脚本；
 * - 按文件名顺序执行 db/migration/V*.sql，每个脚本执行成功后写入版本；
 * - V3 这类改动既有表的脚本，执行前做重复活跃订单预检，避免 ALTER 中途失败；
 * - 生产环境仍建议换 Flyway，这里是演示项目的最小实现。
 */
@Slf4j
@Component
public class DbMigrationRunner implements InitializingBean {

    private static final String MIGRATION_PATTERN = "classpath:db/migration/*.sql";

    @Resource
    private DataSource dataSource;

    @Value("${hmdp.db.auto-migrate:true}")
    private boolean enabled;

    @Override
    public void afterPropertiesSet() throws Exception {
        if (!enabled) {
            log.info("数据库自动迁移已关闭（hmdp.db.auto-migrate=false）");
            return;
        }
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE IF NOT EXISTS tb_schema_version ("
                + "version VARCHAR(64) PRIMARY KEY,"
                + "applied_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");

        org.springframework.core.io.Resource[] scripts =
                new PathMatchingResourcePatternResolver().getResources(MIGRATION_PATTERN);
        // M7-07：按版本号数字自然排序，确保 V10 排在 V9 之后而非 V1 之后
        Arrays.sort(scripts, Comparator.comparingInt(this::versionNumber)
                .thenComparing(r -> r.getFilename() == null ? "" : r.getFilename()));

        for (org.springframework.core.io.Resource script : scripts) {
            String version = versionOf(script);
            if (version == null) {
                continue;
            }
            if (isApplied(jdbc, version)) {
                continue;
            }
            preflight(jdbc, version);
            log.info("执行数据库迁移：{}", script.getFilename());
            try (Connection connection = dataSource.getConnection()) {
                executeScript(connection, script);
            }
            jdbc.update("INSERT INTO tb_schema_version(version) VALUES(?)", version);
            log.info("数据库迁移完成：{}", version);
        }
    }

    /**
     * 按 UTF-8 读取脚本并逐条执行；对“列/索引/表已存在”这类错误容忍，
     * 允许上一次启动在部分 DDL 成功后中断的数据库直接续跑。
     */
    private void executeScript(Connection connection, org.springframework.core.io.Resource resource) throws Exception {
        // 兼容 MySQL 8.0 严格模式：原始课程表 tb_seckill_voucher 含 DEFAULT '0000-00-00 00:00:00'，
        // 执行 ALTER TABLE 迁移时需在当前迁移会话临时放宽 NO_ZERO_DATE
        try (Statement modeStmt = connection.createStatement()) {
            modeStmt.execute("SET SESSION sql_mode = ''");
        } catch (SQLException ignored) {
            // 非 MySQL 数据库或无权限时忽略
        }
        String scriptText = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
        // 本项目迁移脚本只用整行 -- 注释；先剔除注释行，避免注释中的分号干扰切分
        String withoutComments = Arrays.stream(scriptText.split("\\R"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"));
        List<String> statements = new ArrayList<>();
        ScriptUtils.splitSqlScript(withoutComments, ";", statements);
        for (String statement : statements) {
            String sql = statement.trim();
            if (sql.isEmpty()) {
                continue;
            }
            try (Statement jdbcStatement = connection.createStatement()) {
                jdbcStatement.execute(sql);
            } catch (SQLException e) {
                if (isBenignDuplicate(e, sql)) {
                    log.warn("迁移语句跳过（结构已存在或可选索引表不存在）：{}", firstLine(sql));
                } else {
                    throw e;
                }
            }
        }
    }

    private boolean isBenignDuplicate(SQLException e, String sql) {
        int code = e.getErrorCode();
        // 1050 表已存在；1060 列已存在；1061 索引已存在
        if (code == 1050 || code == 1060 || code == 1061) {
            return true;
        }
        // 1146 表不存在：对仅做索引优化的 ALTER TABLE ... ADD INDEX 语句在精简测试库（如 hmdp_it）中容忍跳过
        String upper = sql == null ? "" : sql.toUpperCase();
        return code == 1146 && upper.startsWith("ALTER TABLE") && upper.contains("ADD INDEX");
    }

    private String firstLine(String sql) {
        int index = sql.indexOf('\n');
        return index < 0 ? sql : sql.substring(0, index);
    }

    private String versionOf(org.springframework.core.io.Resource script) {
        String filename = script.getFilename();
        if (filename == null || !filename.endsWith(".sql")) {
            return null;
        }
        return filename.substring(0, filename.length() - ".sql".length());
    }

    private int versionNumber(org.springframework.core.io.Resource script) {
        String filename = script.getFilename();
        if (filename == null || !filename.startsWith("V")) {
            return Integer.MAX_VALUE;
        }
        int sep = filename.indexOf("__");
        if (sep <= 1) {
            return Integer.MAX_VALUE;
        }
        try {
            return Integer.parseInt(filename.substring(1, sep));
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    private boolean isApplied(JdbcTemplate jdbc, String version) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM tb_schema_version WHERE version = ?", Integer.class, version);
        return count != null && count > 0;
    }

    /**
     * V4 会创建唯一索引，先检查历史数据；有重复时直接给出可执行的修复提示。
     */
    private void preflight(JdbcTemplate jdbc, String version) {
        if (!version.startsWith("V4") && !version.startsWith("V5")) {
            return;
        }
        if (!tableExists(jdbc, "tb_voucher_order")) {
            return;
        }
        Integer duplicates = jdbc.queryForObject(
                "SELECT COUNT(1) FROM ("
                        + "SELECT user_id, voucher_id FROM tb_voucher_order "
                        + "WHERE status IN (1,2,3) GROUP BY user_id, voucher_id HAVING COUNT(1) > 1"
                        + ") t", Integer.class);
        if (duplicates != null && duplicates > 0) {
            throw new IllegalStateException("存在 " + duplicates + " 组重复活跃订单，"
                    + "无法创建 uk_active_user_voucher。请先执行 docs/sql/m2-dedup-voucher-order.sql 处理后再启动。");
        }
    }

    private boolean tableExists(JdbcTemplate jdbc, String table) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(1) FROM information_schema.tables "
                        + "WHERE table_schema = DATABASE() AND table_name = ?",
                Integer.class, table);
        return count != null && count > 0;
    }
}
