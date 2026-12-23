package com.hmdp.controller;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.hmdp.config.UploadProperties;
import com.hmdp.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("upload")
public class UploadController {

    private static final Set<String> ALLOWED_IMAGE_SUFFIXES = new HashSet<>(
            Arrays.asList("jpg", "jpeg", "png", "webp", "gif"));

    @Resource
    private UploadProperties uploadProperties;

    @PostMapping("blog")
    public Result uploadImage(@RequestParam("file") MultipartFile image) {
        if (image == null || image.isEmpty()) {
            return Result.fail("上传文件不能为空");
        }
        String originalFilename = image.getOriginalFilename();
        String suffix = StrUtil.subAfter(originalFilename, ".", true);
        if (StrUtil.isBlank(suffix) || !ALLOWED_IMAGE_SUFFIXES.contains(suffix.toLowerCase(Locale.ROOT))) {
            return Result.fail("仅支持上传 jpg/jpeg/png/webp/gif 图片");
        }
        try {
            // 生成新文件名
            String fileName = createNewFileName(suffix.toLowerCase(Locale.ROOT));
            // 保存文件
            image.transferTo(new File(uploadProperties.getImageDir(), fileName));
            // 返回结果
            log.debug("文件上传成功，{}", fileName);
            return Result.ok(fileName);
        } catch (IOException e) {
            throw new RuntimeException("文件上传失败", e);
        }
    }

    @GetMapping("/blog/delete")
    public Result deleteBlogImg(@RequestParam("name") String filename) {
        if (StrUtil.isBlank(filename) || filename.contains("..")) {
            return Result.fail("错误的文件名称");
        }
        Path baseDir = new File(uploadProperties.getImageDir()).toPath().toAbsolutePath().normalize();
        String relative = filename.replaceFirst("^[/\\\\]+", "");
        Path target = baseDir.resolve(relative).normalize();
        if (!target.startsWith(baseDir) || target.equals(baseDir) || Files.isDirectory(target)) {
            return Result.fail("错误的文件名称");
        }
        FileUtil.del(target.toFile());
        return Result.ok();
    }

    private String createNewFileName(String suffix) {
        // 生成目录
        String name = UUID.randomUUID().toString();
        int hash = name.hashCode();
        int d1 = hash & 0xF;
        int d2 = (hash >> 4) & 0xF;
        // 判断目录是否存在
        File dir = new File(uploadProperties.getImageDir(), StrUtil.format("/blogs/{}/{}", d1, d2));
        if (!dir.exists()) {
            dir.mkdirs();
        }
        // 生成文件名
        return StrUtil.format("/blogs/{}/{}/{}.{}", d1, d2, name, suffix);
    }
}
