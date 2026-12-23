package com.hmdp.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 启动期配置自检：把“缺配置导致的 500 / NPE”提前成一条人能看懂的启动错误。
 * 只校验必要项；外部依赖（MySQL / Redis / RocketMQ / Qdrant）是否在线由 /actuator/health 负责。
 */
@Slf4j
@Component
public class StartupConfigValidator implements InitializingBean {

    @Resource
    private Environment environment;

    @Resource
    private UploadProperties uploadProperties;

    @Override
    public void afterPropertiesSet() {
        List<String> problems = new ArrayList<>();

        String dbPassword = environment.getProperty("spring.datasource.password");
        if (dbPassword == null || dbPassword.trim().isEmpty()) {
            problems.add("DB_PASSWORD 未设置：请在 %USERPROFILE%\\.hmdp\\hmdp.env 中填写，"
                    + "或在启动前 export DB_PASSWORD=***");
        }
        String dbUrl = environment.getProperty("spring.datasource.url");
        if (dbUrl == null || dbUrl.trim().isEmpty()) {
            problems.add("DB_URL 未设置：例如 jdbc:mysql://127.0.0.1:3306/hmpd?...");
        }

        if (!problems.isEmpty()) {
            throw new IllegalStateException("启动配置不完整：\n - " + String.join("\n - ", problems));
        }

        File imageDir = new File(uploadProperties.getImageDir());
        if (!imageDir.isDirectory()) {
            log.warn("上传目录不存在，图片上传会失败：{}（可用 IMAGE_UPLOAD_DIR 覆盖）", imageDir.getAbsolutePath());
        }
    }
}
