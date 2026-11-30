package com.qrstudio.upload;

import com.qrstudio.common.FileValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 分片上传的落盘与合并。
 *
 * <p><b>为什么要有这个类：</b>本站后端自己允许 500MB，但请求要先过 Cloudflare，
 * 而 CF 的单请求体上限按套餐死卡在 100MB（Free/Pro）、200MB（Business），
 * 超了就在边缘返回 413，请求根本到不了 Spring。把大文件切成 8MB 一片后，
 * 每一片都远低于任何一层代理的上限，整条链路上就不再存在「文件太大」这回事。
 *
 * <p><b>磁盘布局</b>（{@code {app.upload.dir}} 下面）：
 * <pre>
 *   .chunks/{uploadId}/meta.properties   本次上传的元信息，进程重启后仍可续传
 *   .chunks/{uploadId}/000000.part       第 0 片
 *   .chunks/{uploadId}/000001.part       第 1 片 …
 *   up-xxxx.part → {sha256}{ext}         合并完成后落在正式目录，与一次性上传同一套去重规则
 * </pre>
 *
 * <p><b>为什么不直接边收边追加到同一个文件：</b>并发上传时（前端默认 3 路并发）
 * 多线程追加同一个文件需要外部锁，且任一连接断开都会留下「中间缺一段」的脏文件、
 * 事后无法判断缺的是哪一段。每片独立成文件后，缺片可以精确报出序号，重传只补那一片。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChunkedUploadService {

    /**
     * 单片刻度。
     *
     * <p><b>2026-11-29 由 8MB 降到 4MB</b>，原因是实测撞到了 Cloudflare 的 524：
     * CF 在「源站 100 秒内没有响应」时直接掐断，而慢速上行（家宽 / 4G）下
     * 8MB 一片、3 路并发会把带宽摊薄，单片耗时逼近甚至越过 100 秒，
     * 于是前几片随机 524、靠客户端重试才补齐。4MB 让单片耗时直接减半，
     * 配合前端并发降到 2 路，每片都能稳稳落在超时线以内。
     *
     * <p>同时它仍然远低于 CF 最低档的 100MB（25 倍余量），
     * 单片失败重传的代价也只有 4MB。
     */
    public static final int CHUNK_SIZE = 4 * 1024 * 1024;

    /** 上传会话最长存活时间：超过这个时间未完成的分片目录由定时任务清掉 */
    private static final int SESSION_TTL_HOURS = 24;

    private static final int BUFFER_SIZE = 64 * 1024;

    /** 只接受服务端自己发出的 32 位 hex id，从根上杜绝 {@code ../} 之类的路径穿越 */
    private static final Pattern UPLOAD_ID = Pattern.compile("^[0-9a-f]{32}$");

    private final FileValidator fileValidator;

    /** 合并后的视频若 moov 在尾部，交给它重封装一份可边下边播的副本 */
    private final Mp4Faststart mp4Faststart;

    /** H.265（iPhone 默认格式）在微信/小米浏览器上放不了，交给它在后台转 H.264 */
    private final VideoCompat videoCompat;

    @Value("${app.upload.dir:data/uploads}")
    private String uploadDirPath;

    @Value("${app.upload.max-file-size-mb:500}")
    private long maxFileSizeMb;

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /**
     * 合并结果缓存。合并成功后分片目录就被删了，此时若「complete 的响应」在网络上丢了，
     * 客户端重试会拿到 410，只能从头再传 500MB。缓存住 uploadId → 成品，
     * 让 complete 变成幂等操作，顺手把这个最贵的失败模式消掉。
     */
    private final Map<String, Completed> completed = new ConcurrentHashMap<>();

    /**
     * complete 的串行化锁：uploadId → 锁对象。
     *
     * <p>合并成功会删分片，并发进来的第二个 complete 会读到「片没了」而报 500。
     * 客户端恰恰是「超时后重试」进来的，等于把最贵的失败模式放大成必然失败。
     * 生命周期跟 {@link #completed} 一致，由每日清理任务回收，不会无限增长。
     */
    private final Map<String, Object> completing = new ConcurrentHashMap<>();

    private static final long COMPLETED_TTL_MILLIS = 2 * 60 * 60 * 1000L;

    private record Completed(StoredFile file, long at) {
    }

    /** 一次上传会话的元信息；全部字段在 init 时确定，之后只读 */
    public record Session(String id, String fileName, long fileSize, String contentType, int totalChunks) {
    }

    /** init 的返回值：客户端据此切分文件 */
    public record InitResult(String uploadId, int chunkSize, int totalChunks) {
    }

    /** 合并完成后的成品，字段与一次性上传返回的 item 完全一致 */
    public record StoredFile(String id, String name, String url, long size, String type) {
    }

    // ---------------------------------------------------------------- 对外接口

    /**
     * 开一个上传会话。文件类型 / 大小 / 文件名合规性在这里一次性判掉，
     * 免得用户传完 500MB 才被告诉「这个格式不支持」。
     */
    public InitResult init(String fileName, long fileSize, String contentType) {
        if (fileName == null || fileName.isBlank()) {
            throw ChunkUploadException.badRequest("未提供文件名");
        }
        if (fileSize <= 0) {
            throw ChunkUploadException.badRequest("上传文件为空");
        }

        long maxBytes = maxFileSizeMb * 1024 * 1024;
        FileValidator.ValidationResult meta = fileValidator.validateMeta(fileName, fileSize, maxBytes);
        if (!meta.isValid()) {
            throw ChunkUploadException.badRequest(meta.getMessage());
        }

        int totalChunks = (int) ((fileSize + CHUNK_SIZE - 1) / CHUNK_SIZE);
        String uploadId = UUID.randomUUID().toString().replace("-", "");
        Session session = new Session(uploadId, fileName, fileSize, contentType, totalChunks);

        try {
            Path dir = sessionDir(uploadId);
            Files.createDirectories(dir);
            writeMeta(dir, session);
        } catch (IOException e) {
            throw new ChunkUploadException(500, "无法创建上传会话目录：" + e.getMessage());
        }

        sessions.put(uploadId, session);
        log.info("分片上传开始：{}（{} 字节，{} 片）id={}", fileName, fileSize, totalChunks, uploadId);
        return new InitResult(uploadId, CHUNK_SIZE, totalChunks);
    }

    /**
     * 写入一片。同一片重复写入是幂等的（直接覆盖），所以客户端重试不需要先清理。
     *
     * @return 该会话目前已落盘的累计字节数，供前端做进度校准
     */
    public long writeChunk(String uploadId, int index, byte[] data) {
        Session session = requireSession(uploadId);
        if (data == null || data.length == 0) {
            throw ChunkUploadException.badRequest("分片内容为空");
        }
        if (index < 0 || index >= session.totalChunks()) {
            throw ChunkUploadException.badRequest(
                    "分片序号越界：收到 " + index + "，本次上传共 " + session.totalChunks() + " 片");
        }

        long expected = expectedChunkLength(session, index);
        if (data.length != expected) {
            throw ChunkUploadException.badRequest(
                    "第 " + (index + 1) + " 片大小不符：应为 " + expected + " 字节，实际 " + data.length + " 字节");
        }

        try {
            Files.write(chunkFile(uploadId, index), data);
        } catch (IOException e) {
            throw new ChunkUploadException(500, "分片写入失败：" + e.getMessage());
        }
        return receivedBytes(uploadId, session.totalChunks());
    }

    /**
     * 合并所有分片并落到正式目录。
     *
     * <p>合并前先逐片核对存在性与字节数——缺片时直接说缺第几片，
     * 而不是抛一个「文件损坏」让用户重传整个 500MB。
     */
    public StoredFile complete(String uploadId) {
        if (uploadId == null || !UPLOAD_ID.matcher(uploadId).matches()) {
            throw ChunkUploadException.gone("上传会话无效，请重新选择文件");
        }
        // 同一个 uploadId 的 complete 必须串行：合并成功后分片目录会被删掉，
        // 两个请求并发进来时，后一个会在「读第 N 片」时发现文件没了，
        // 抛 500「文件合并失败」—— 而客户端恰好是「超时 → 重试」进来的（faststart 慢时常见），
        // 于是三次重试全废，用户被迫重传几百 MB。加锁后第二个请求直接命中下面的缓存。
        Object lock = completing.computeIfAbsent(uploadId, k -> new Object());
        synchronized (lock) {
            return completeLocked(uploadId);
        }
    }

    private StoredFile completeLocked(String uploadId) {
        // 重试的 complete：成品已经在磁盘上了，直接回上次的结果
        Completed cached = completed.get(uploadId);
        if (cached != null && System.currentTimeMillis() - cached.at() < COMPLETED_TTL_MILLIS) {
            return cached.file();
        }

        Session session = requireSession(uploadId);

        // 1. 齐全性校验
        long declaredTotal = 0;
        for (int i = 0; i < session.totalChunks(); i++) {
            Path chunk = chunkFile(uploadId, i);
            if (!Files.isRegularFile(chunk)) {
                throw ChunkUploadException.conflict(
                        "第 " + (i + 1) + "/" + session.totalChunks() + " 片还没传到，请重试这一步");
            }
            try {
                long actual = Files.size(chunk);
                long expected = expectedChunkLength(session, i);
                if (actual != expected) {
                    throw ChunkUploadException.conflict(
                            "第 " + (i + 1) + " 片不完整（" + actual + "/" + expected + " 字节），请重传该片");
                }
                declaredTotal += actual;
            } catch (IOException e) {
                throw new ChunkUploadException(500, "读取分片失败：" + e.getMessage());
            }
        }
        if (declaredTotal != session.fileSize()) {
            throw ChunkUploadException.conflict("分片总大小 " + declaredTotal
                    + " 字节与声明的 " + session.fileSize() + " 字节不一致，请重新上传");
        }

        File uploadDir = uploadRoot().toFile();
        if (!uploadDir.exists() && !uploadDir.mkdirs()) {
            throw new ChunkUploadException(500, "服务端存储目录不可用，请联系管理员");
        }

        File tempFile = null;
        // 视频/附件卡片在前端靠 type 前缀选图标（item.type.startsWith('video')），
        // null 会直接抛异常，所以这里兜一个底
        String contentType = session.contentType() == null || session.contentType().isBlank()
                ? "application/octet-stream"
                : session.contentType();

        try {
            // 2. 头部嗅探：拿第一片的前 64 字节做魔数校验，挡住「改扩展名伪装」
            byte[] header = readHeader(chunkFile(uploadId, 0));
            FileValidator.ValidationResult headerCheck = fileValidator.validateHeader(session.fileName(), header);
            if (!headerCheck.isValid()) {
                abort(uploadId);
                throw ChunkUploadException.badRequest(headerCheck.getMessage());
            }

            // 3. 顺序拼接 + 增量 SHA-256：内存占用恒定为 BUFFER_SIZE，与文件大小无关
            tempFile = File.createTempFile("up-", ".part", uploadDir);
            String hash = concatWithDigest(uploadId, session.totalChunks(), tempFile);

            int dotIdx = session.fileName().lastIndexOf('.');
            String ext = dotIdx >= 0 ? session.fileName().substring(dotIdx).toLowerCase() : ".bin";
            File targetFile = new File(uploadDir, hash + ext);

            // 4. 相同内容秒传复用，与一次性上传共用同一套去重规则
            if (targetFile.exists()) {
                Files.deleteIfExists(tempFile.toPath());
            } else {
                // 5. 手机拍的 mp4（尤其 iPhone）常把 moov 排在 mdat 之后。桌面浏览器会跳到
                //    文件末尾读索引，微信 X5 / 部分安卓不会 —— 只能整包下完才出第一帧，
                //    253MB 的视频在手机上就是「一直黑屏转圈」。落盘前顺手把索引前置。
                //    注意：修复失败只会退回原文件，绝不让一次成功的上传失败。
                if (mp4Faststart.supports(ext) && !mp4Faststart.moovAtFront(tempFile)) {
                    File fixed = mp4Faststart.rewrite(tempFile, uploadDir, ext);
                    if (fixed != null) {
                        Files.deleteIfExists(tempFile.toPath());
                        tempFile = fixed;
                    }
                }
                Files.move(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            tempFile = null;

            // 6. 编码兼容：iPhone 默认录的 H.265 在微信 / 小米浏览器上放不出来，
            //    这一步只提交后台任务立即返回 —— 242MB 转码要几分钟，同步做必被
            //    Cloudflare 的 100 秒超时掐成 524。去重命中时也要提交：
            //    上一次可能转了但失败，或者根本还没轮到这个文件。
            videoCompat.submitIfNeeded(targetFile, ext);

            discardChunks(uploadId); // 分片目录已经没用了，合并成功就立刻清掉
            log.info("分片上传完成：{}（{} 字节，{} 片）-> {}", session.fileName(),
                    session.fileSize(), session.totalChunks(), targetFile.getName());

            StoredFile stored = new StoredFile(
                    UUID.randomUUID().toString().substring(0, 10),
                    session.fileName(),
                    "/uploads/" + hash + ext,
                    session.fileSize(),
                    contentType);
            completed.put(uploadId, new Completed(stored, System.currentTimeMillis()));
            return stored;
        } catch (IOException e) {
            throw new ChunkUploadException(500, "文件合并失败：" + e.getMessage());
        } finally {
            if (tempFile != null) {
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
            }
        }
    }

    /** 放弃上传：删掉分片目录、会话与合并结果缓存。客户端主动取消（DELETE）时调用 */
    public void abort(String uploadId) {
        if (uploadId == null || !UPLOAD_ID.matcher(uploadId).matches()) {
            return;
        }
        completed.remove(uploadId);
        discardChunks(uploadId);
    }

    /** 只清分片目录与会话；合并成功后调用，此时合并结果缓存要留着给重试的 complete 用 */
    private void discardChunks(String uploadId) {
        sessions.remove(uploadId);
        Path dir = sessionDir(uploadId);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 单个文件删不掉不影响其余
                }
            });
        } catch (IOException e) {
            log.debug("清理分片目录失败 {}: {}", dir, e.getMessage());
        }
    }

    /**
     * 每天清理超过 24 小时仍未完成的分片目录。
     * 用户关掉浏览器、断网、换设备都会留下这种「半截」数据，一次 500MB 不算小。
     */
    @Scheduled(cron = "0 20 4 * * ?")
    public void sweepStaleSessions() {
        Path root = chunkRoot();
        if (!Files.isDirectory(root)) {
            return;
        }
        Instant threshold = Instant.now().minus(SESSION_TTL_HOURS, ChronoUnit.HOURS);
        int removed = 0;
        try (Stream<Path> stream = Files.list(root)) {
            for (Path dir : stream.toList()) {
                try {
                    if (Files.isDirectory(dir) && Files.getLastModifiedTime(dir).toInstant().isBefore(threshold)) {
                        abort(dir.getFileName().toString());
                        removed++;
                    }
                } catch (IOException e) {
                    log.debug("清理分片目录失败 {}: {}", dir, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("扫描分片目录失败 {}: {}", root, e.getMessage());
        }
        // 内存里残留的会话如果目录已经没了，一并丢掉，防止 map 无限增长
        sessions.entrySet().removeIf(e -> !Files.isDirectory(sessionDir(e.getKey())));
        long now = System.currentTimeMillis();
        completed.entrySet().removeIf(e -> now - e.getValue().at() > COMPLETED_TTL_MILLIS);
        // 锁对象与成品缓存同生命周期：缓存没了就没人会再拿这个 id 来 complete
        completing.keySet().removeIf(id -> !completed.containsKey(id));
        if (removed > 0) {
            log.info("清理未完成的分片上传 {} 个", removed);
        }
    }

    // ---------------------------------------------------------------- 内部实现

    private Session requireSession(String uploadId) {
        if (uploadId == null || !UPLOAD_ID.matcher(uploadId).matches()) {
            throw ChunkUploadException.gone("上传会话无效，请重新选择文件");
        }
        Session cached = sessions.get(uploadId);
        if (cached != null) {
            return cached;
        }
        // 进程重启后内存里的会话丢了，但分片还在磁盘上——从 meta.properties 恢复，避免用户白传
        Session restored = readMeta(sessionDir(uploadId));
        if (restored == null) {
            throw ChunkUploadException.gone("上传会话已过期，请重新上传");
        }
        sessions.put(uploadId, restored);
        return restored;
    }

    private long expectedChunkLength(Session session, int index) {
        long start = (long) index * CHUNK_SIZE;
        return Math.min(CHUNK_SIZE, session.fileSize() - start);
    }

    private long receivedBytes(String uploadId, int totalChunks) {
        long sum = 0;
        for (int i = 0; i < totalChunks; i++) {
            Path chunk = chunkFile(uploadId, i);
            try {
                if (Files.isRegularFile(chunk)) {
                    sum += Files.size(chunk);
                }
            } catch (IOException ignored) {
                // 统计用，读不到就当这片还没到
            }
        }
        return sum;
    }

    private String concatWithDigest(String uploadId, int totalChunks, File tempFile) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 不可用", e);
        }
        try (OutputStream raw = new FileOutputStream(tempFile);
             OutputStream out = new DigestOutputStream(new BufferedOutputStream(raw, BUFFER_SIZE), digest)) {
            for (int i = 0; i < totalChunks; i++) {
                Files.copy(chunkFile(uploadId, i), out);
            }
        }
        return toHex(digest.digest());
    }

    private byte[] readHeader(Path firstChunk) throws IOException {
        try (InputStream in = Files.newInputStream(firstChunk)) {
            return in.readNBytes(FileValidator.HEADER_SNIFF_BYTES);
        }
    }

    private Path uploadRoot() {
        return Path.of(uploadDirPath).toAbsolutePath().normalize();
    }

    private Path chunkRoot() {
        return uploadRoot().resolve(".chunks");
    }

    private Path sessionDir(String uploadId) {
        return chunkRoot().resolve(uploadId);
    }

    private Path chunkFile(String uploadId, int index) {
        return sessionDir(uploadId).resolve(String.format("%06d.part", index));
    }

    private void writeMeta(Path dir, Session session) throws IOException {
        Properties props = new Properties();
        props.setProperty("id", session.id());
        props.setProperty("name", session.fileName());
        props.setProperty("size", String.valueOf(session.fileSize()));
        props.setProperty("type", session.contentType() == null ? "" : session.contentType());
        props.setProperty("chunks", String.valueOf(session.totalChunks()));
        Path tmp = dir.resolve("meta.properties.tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            props.store(out, null);
        }
        Files.move(tmp, dir.resolve("meta.properties"), StandardCopyOption.REPLACE_EXISTING);
    }

    private Session readMeta(Path dir) {
        Path meta = dir.resolve("meta.properties");
        if (!Files.isRegularFile(meta)) {
            return null;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(meta)) {
            props.load(in);
            return new Session(
                    props.getProperty("id"),
                    props.getProperty("name"),
                    Long.parseLong(props.getProperty("size", "0")),
                    props.getProperty("type"),
                    Integer.parseInt(props.getProperty("chunks", "0")));
        } catch (IOException | NumberFormatException e) {
            log.debug("读取上传元信息失败 {}: {}", meta, e.getMessage());
            return null;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
