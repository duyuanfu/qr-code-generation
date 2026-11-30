package com.qrstudio.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qrstudio.entity.DynamicQr;
import com.qrstudio.mapper.DynamicQrMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 从回收站彻底删除活码：数据库记录 + 本地文件，不可恢复。
 *
 * <p><b>为什么单独一个 service：</b>这是全站唯一会真正抹掉数据的入口，
 * 值得把「删什么、不删什么、怎么防止误删别人的文件」集中写清楚，
 * 而不是散在 controller 的 switch 里。
 *
 * <p><b>三道闸门，缺一不可：</b>
 * <ol>
 *   <li><b>只删回收站里的</b>。还在用的活码即使被选中也直接跳过 ——
 *       硬删除一旦误触就是客户物料上的码全线失效，不能靠前端按钮藏起来防。</li>
 *   <li><b>文件先查引用</b>。上传走 SHA-256 内容哈希去重，同一个文件可能被多个活码
 *       共用（客户重复上传同一份 PDF 很常见）。只有「除这批待删活码外没人引用」
 *       才删物理文件，否则删掉会连带把别的活码打成 404。</li>
 *   <li><b>先提交数据库，再动磁盘</b>。反过来的话，事务回滚会留下「记录还在、
 *       文件没了」的烂摊子，比少删一个文件严重得多。</li>
 * </ol>
 *
 * <p><b>为什么连 scan_logs 一起删：</b>记录都删了，留着一堆指向不存在活码的
 * 扫码日志只会让统计口径变脏。这里是唯一允许删 scan_logs 的地方 ——
 * 软删除（进回收站）那条路径仍然一条日志都不动。
 */
@Slf4j
@Service
public class QrPurgeService {

    /** 上传文件名形如 {64 位 hex}{扩展名}，只认这个形状，从根上杜绝路径穿越 */
    private static final String UPLOAD_PREFIX = "/uploads/";

    private final DynamicQrMapper dynamicQrMapper;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final File uploadDir;

    public QrPurgeService(DynamicQrMapper dynamicQrMapper,
                          JdbcTemplate jdbcTemplate,
                          ObjectMapper objectMapper,
                          PlatformTransactionManager transactionManager,
                          @Value("${app.upload.dir:data/uploads}") String uploadDirPath) {
        this.dynamicQrMapper = dynamicQrMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.uploadDir = new File(uploadDirPath).getAbsoluteFile();
    }

    /** 一次彻底删除的结果，直接回给前端做提示 */
    public record PurgeResult(int purged, int skipped, int filesDeleted, long freedBytes) {
        public String message() {
            StringBuilder sb = new StringBuilder();
            sb.append("已彻底删除 ").append(purged).append(" 条活码");
            if (filesDeleted > 0) {
                sb.append("、").append(filesDeleted).append(" 个本地文件（")
                        .append(readableBytes(freedBytes)).append("）");
            }
            if (skipped > 0) {
                sb.append("；").append(skipped).append(" 条不在回收站，已跳过");
            }
            return sb.toString();
        }

        private static String readableBytes(long bytes) {
            if (bytes >= 1024L * 1024 * 1024) {
                return String.format("%.1f GB", bytes / 1024.0 / 1024 / 1024);
            }
            if (bytes >= 1024L * 1024) {
                return String.format("%.1f MB", bytes / 1024.0 / 1024);
            }
            return (bytes / 1024) + " KB";
        }
    }

    /**
     * 彻底删除一批活码。
     *
     * @param ids 前端选中的 id，可能混入不在回收站的（并发场景），会被跳过并计入 skipped
     */
    public PurgeResult purge(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return new PurgeResult(0, 0, 0, 0);
        }

        // 只读 id / media_urls 两列：media_urls 是 LONGTEXT，但这里就是要它的内容
        List<DynamicQr> rows = dynamicQrMapper.selectList(new LambdaQueryWrapper<DynamicQr>()
                .select(DynamicQr::getId, DynamicQr::getShortCode, DynamicQr::getMediaUrls, DynamicQr::getDeletedAt)
                .in(DynamicQr::getId, ids));

        List<String> purgable = new ArrayList<>();
        for (DynamicQr qr : rows) {
            // 闸门 1：还在用的活码不删，哪怕前端传了 id
            if (qr.getDeletedAt() != null) {
                purgable.add(qr.getId());
            }
        }
        int skipped = ids.size() - purgable.size();
        if (purgable.isEmpty()) {
            return new PurgeResult(0, skipped, 0, 0);
        }

        // 先把候选文件名收集出来（去重：一个活码可能多文件，多个活码可能共用同名文件）
        Set<String> candidates = new LinkedHashSet<>();
        for (DynamicQr qr : rows) {
            if (qr.getDeletedAt() == null) {
                continue;
            }
            candidates.addAll(parseUploadNames(qr.getMediaUrls()));
        }

        // 闸门 2：逐个判引用；只留下「除这批外没人用」的
        List<File> toDelete = new ArrayList<>();
        for (String name : candidates) {
            if (referencedByOthers(name, purgable)) {
                log.info("保留文件 {}：仍被其他活码引用", name);
                continue;
            }
            File f = new File(uploadDir, name);
            if (f.isFile()) {
                toDelete.add(f);
            }
            // 转码标记跟着一起清，否则残留标记会让人以为文件还在
            toDelete.add(new File(uploadDir, name + ".h264"));
            toDelete.add(new File(uploadDir, name + ".h265-failed"));
        }

        // 闸门 3：先落数据库，提交后再删盘
        transactionTemplate.executeWithoutResult(status -> {
            Object[] args = purgable.toArray();
            String in = placeholders(purgable.size());
            int logs = jdbcTemplate.update("DELETE FROM scan_logs WHERE qr_id IN " + in, args);
            int qrs = dynamicQrMapper.delete(new LambdaQueryWrapper<DynamicQr>().in(DynamicQr::getId, purgable));
            log.info("彻底删除活码：{} 条（扫码日志 {} 条）", qrs, logs);
        });

        int filesDeleted = 0;
        long freed = 0;
        for (File f : toDelete) {
            if (!f.isFile()) {
                continue;
            }
            long len = f.length();
            try {
                Files.deleteIfExists(f.toPath());
                filesDeleted++;
                freed += len;
            } catch (IOException e) {
                // 文件被占用（Windows 开发机常见）不该让整次操作失败：记录已经删了，
                // 这个文件变成孤儿，交给离线 GC 比回滚事务好
                log.warn("删除文件失败 {}: {}", f.getName(), e.getMessage());
            }
        }

        return new PurgeResult(purgable.size(), skipped, filesDeleted, freed);
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 从 media_urls JSON 里抽出 /uploads/ 下的文件名。
     *
     * <p>解析失败就当没有文件 —— 宁可留下孤儿文件，也不能因为一段脏 JSON
     * 让整个删除操作抛异常（那时数据库已经删了一半）。
     */
    private Set<String> parseUploadNames(String mediaUrlsJson) {
        Set<String> names = new LinkedHashSet<>();
        if (mediaUrlsJson == null || mediaUrlsJson.isBlank()) {
            return names;
        }
        try {
            JsonNode root = objectMapper.readTree(mediaUrlsJson);
            if (root == null || !root.isArray()) {
                return names;
            }
            for (JsonNode node : root) {
                String url = node.path("url").asText("");
                String name = fileNameOf(url);
                if (name != null) {
                    names.add(name);
                }
            }
        } catch (Exception e) {
            log.warn("media_urls 解析失败，跳过其文件清理: {}", e.getMessage());
        }
        return names;
    }

    /** 只接受 /uploads/xxx 形式的相对地址；外链（http…）不归我们管 */
    private static String fileNameOf(String url) {
        if (url == null || !url.startsWith(UPLOAD_PREFIX)) {
            return null;
        }
        String name = url.substring(UPLOAD_PREFIX.length());
        // 去掉可能的查询串，再取最后一段，任何含路径分隔符的都丢弃
        int q = name.indexOf('?');
        if (q >= 0) {
            name = name.substring(0, q);
        }
        if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            return null;
        }
        return name;
    }

    /**
     * 文件是否还被「这批待删活码之外」的记录引用。
     *
     * <p>用 LIKE 而不是把整表 media_urls 读出来做字符串包含：表里可能有几百条
     * 几 MB 的 JSON，为了几个文件全量读一遍不值当。文件名是 64 位 hash，
     * 不存在需要转义的 `%` / `_`。
     */
    private boolean referencedByOthers(String fileName, List<String> purgingIds) {
        Object[] args = new Object[purgingIds.size() + 1];
        for (int i = 0; i < purgingIds.size(); i++) {
            args[i] = purgingIds.get(i);
        }
        args[purgingIds.size()] = "%" + fileName + "%";
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dynamic_qrs WHERE id NOT IN " + placeholders(purgingIds.size())
                        + " AND media_urls LIKE ?",
                Integer.class, args);
        return count != null && count > 0;
    }

    private static String placeholders(int n) {
        return "(" + String.join(",", Collections.nCopies(n, "?")) + ")";
    }
}
