package com.qrstudio.pdf;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.stream.Stream;

/**
 * 盖章产物是纯缓存，删了能重建 —— 所以这里可以放心按「最后访问时间」淘汰。
 *
 * <p>为什么要淘汰：每个 (原文件, 版式, shortCode) 组合一份，改一次位置就多一份。
 * 一份 20MB 的标书盖十次位置就是 200MB。30 天没人来取的，基本不会再有人取了。
 */
@Slf4j
@Component
public class PdfStampCleanupTask {

    private static final int RETENTION_DAYS = 30;
    /**
     * 生成中途被 kill 留下的半截文件，1 小时后清。
     * 文件名形如 {@code xxx-<version>.pdf.<8位随机>.tmp}，所以按后缀判断。
     */
    private static final int TMP_RETENTION_HOURS = 1;

    @Value("${app.pdf-stamp.dir:data/pdf-stamp}")
    private String stampDirPath;

    /** 每天 04:40，避开使用高峰 */
    @Scheduled(cron = "0 40 4 * * ?")
    public void cleanup() {
        Path root = Path.of(stampDirPath);
        if (!Files.isDirectory(root)) {
            return;
        }
        Instant staleBefore = Instant.now().minus(RETENTION_DAYS, ChronoUnit.DAYS);
        Instant tmpBefore = Instant.now().minus(TMP_RETENTION_HOURS, ChronoUnit.HOURS);
        int removed = 0;
        try (Stream<Path> stream = Files.list(root)) {
            for (Path file : stream.toList()) {
                try {
                    FileTime modified = Files.getLastModifiedTime(file);
                    boolean tmp = file.getFileName().toString().endsWith(".tmp");
                    Instant threshold = tmp ? tmpBefore : staleBefore;
                    if (modified.toInstant().isBefore(threshold)) {
                        Files.deleteIfExists(file);
                        removed++;
                    }
                } catch (IOException e) {
                    log.debug("删除盖章缓存失败 {}: {}", file.getFileName(), e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("扫描盖章缓存目录失败: {}", e.getMessage());
        }
        if (removed > 0) {
            log.info("PDF 盖章缓存清理完成：删除 {} 个文件", removed);
        }
    }
}
