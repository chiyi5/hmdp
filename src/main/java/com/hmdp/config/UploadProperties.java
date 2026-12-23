package com.hmdp.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import javax.validation.constraints.NotBlank;

/**
 * 上传目录等本地路径配置。
 * 以前写死在 SystemConstants 里，换机器就会把图片写到不存在的目录。
 */
@Data
@Component
@ConfigurationProperties(prefix = "hmdp.upload")
public class UploadProperties {

    /** Nginx 静态资源目录，例如 .../nginx-1.18.0/html/hmdp/imgs */
    @NotBlank
    private String imageDir;
}
