package com.qrstudio.upload;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 上传完成后的媒体后处理：H.265 → H.264 转码，以及 mp4 的 moov 前置。
 *
 * <p><b>为什么必须做（转码）：</b>iPhone 默认「高效」格式录出来的是 HEVC，桌面 Chrome、Safari
 * 都能放，但微信 X5 内核与相当一部分 MIUI / 国产浏览器<b>不具备 HEVC 解码能力</b>
 * （专利授权问题，不是性能问题），表现就是黑屏、一直转圈、或「无法播放此视频」。
 * 客户端换浏览器没用，唯一的解法是服务端把编码换成 H.264 —— 这是所有移动端的交集。
 *
 * <p><b>为什么必须做（moov）：</b>手机拍摄的 mp4 常把索引排在文件末尾，微信 / 安卓不会
 * 跳到末尾去读，只能整包下完才出第一帧，几百 MB 的视频在手机上就是一直黑屏，见 {@link Mp4Faststart}。
 *
 * <p><b>为什么都放在后台：</b>转码 242MB 要几分钟；moov 前置虽然只是 {@code -c copy}，
 * 也要读完整份再写一份。这两件事挂在 {@code complete} 请求里同步做，必然撞上
 * Cloudflare 的「源站 100 秒无响应 → 524」，客户端随即重试 —— 一次成功的上传
 * 被放大成失败。因此这里只做「提交任务」，立即返回；两件事都在同一个后台单线程队列里
 * 串行完成，跑完<b>原地替换</b>同名文件 —— 数据库里的 URL 不用动，也不需要通知任何人。
 *
 * <p>放在同一个队列里而不是各开一个线程池，是因为它们操作的是同一个文件：
 * 两个 ffmpeg 同时读写同一份字节，轻则白费 CPU，重则互相覆盖。串行反而更快、更安全。
 *
 * <p><b>幂等与防重试：</b>
 * <ul>
 *   <li>{@code xxx.mp4.h264} 标记文件 = 已经处理过（编码兼容且索引已前置），永不再碰</li>
 *   <li>{@code xxx.mp4.h265-failed} 标记 = 转码试过但失败，不再无限重试（避免 CPU 打满）</li>
 * </ul>
 *
 * <p><b>失败一律降级</b>：转码 / 重封装失败就保留原文件，绝不影响一次已经成功的上传。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VideoCompat {

    /** 只有这些容器需要/能转。webm、mkv 不在此列（浏览器原生支持 VP9/AV1） */
    private static final Set<String> CONTAINERS = Set.of(".mp4", ".m4v", ".mov");

    /** 已经能播的编码，探测到就直接打标记跳过 */
    private static final Set<String> WEB_SAFE = Set.of("h264", "vp8", "vp9", "av1");

    private static final String MARKER_OK = ".h264";
    private static final String MARKER_FAILED = ".h265-failed";

    /**
     * 转码超时上限。
     *
     * <p>给得比较宽：242MB 1080p 在 2 核小机器上 veryfast 大约 6~10 分钟，
     * 但服务器同时还在处理别的请求，留一倍余量。卡死的进程必须能被打掉，
     * 否则单线程队列会被一个坏文件堵死，之后所有视频都排不进去。
     */
    private static final long TRANSCODE_TIMEOUT_SECONDS = 40 * 60;

    /**
     * 输出分辨率上限：长边 1920，短边按比例，小视频不放大的。
     *
     * <p><b>为什么必须限：</b>iPhone 现在默认就能录 4K，而下面的 {@code -level 4.1} 是写死的 ——
     * 1440p / 4K 的帧尺寸已经超出 level 4.1 的上限。实测 ffmpeg <b>不会报错</b>，
     * 照样把输出标成 {@code level=41}，于是得到一个「自称 1080p 的 4K 流」。
     * 这种不合规的流，部分安卓硬解器会直接拒绝或花屏，等于把「播不了」换了个原因。
     *
     * <p>限到 1080p 后 level 4.1 恰好合规（1080p30 只需 4.0），顺带把 200MB+ 的
     * 手机素材压到几十 MB —— 扫码场景本来也不需要 4K。
     * 横屏取宽 1920、竖屏取高 1920；{@code min()} 保证比 1080p 还小的视频不会被放大。
     */
    private static final String SCALE_FILTER =
            "scale='if(gt(iw,ih),min(1920,iw),-2)':'if(gt(iw,ih),-2,min(1920,ih))'";

    /** moov 前置：与转码共用同一条串行队列，避免两个 ffmpeg 同时读写同一个文件 */
    private final Mp4Faststart mp4Faststart;

    @Value("${app.gif.ffmpeg:ffmpeg}")
    private String ffmpegPath = "ffmpeg";

    @Value("${app.gif.ffprobe:ffprobe}")
    private String ffprobePath = "ffprobe";

    /** 转码档位：veryfast 在画质/耗时之间最平衡；crf 22 视觉无损，体积约等于原片 */
    @Value("${app.upload.transcode.crf:22}")
    private String crf = "22";

    @Value("${app.upload.transcode.preset:veryfast}")
    private String preset = "veryfast";

    /**
     * 单线程池 + 有界队列。
     *
     * <p>为什么是单线程：转码吃满 CPU，两路并发只会让两个视频都变慢，
     * 还会把 Web 请求线程饿死。串行处理反而总吞吐更高。
     * 队列上限 16：积压再多说明服务器扛不住，直接拒绝比默默排两小时更诚实。
     */
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16),
            r -> {
                Thread t = new Thread(r, "video-compat");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

    private final AtomicInteger queued = new AtomicInteger();

    /** 只缓存「可用」；不可用不缓存，装好 ffmpeg 后无需重启 */
    private volatile Boolean toolsReady;

    /** 启动后扫描存量视频（老版本传上来的 H.265 不会自己好），可关 */
    @Value("${app.upload.transcode.scan-on-startup:true}")
    private boolean scanOnStartup;

    @Value("${app.upload.dir:data/uploads}")
    private String uploadDirPath;

    /**
     * 提交一次兼容性检查。调用方（上传完成处）拿到控制权就返回，不等结果。
     *
     * @param file 已经落盘的正式文件（不是临时文件），转码成功后会被原地覆盖
     * @param ext  原始扩展名（含点）
     */
    public void submitIfNeeded(File file, String ext) {
        if (file == null || !file.isFile() || file.length() == 0) {
            return;
        }
        if (ext == null || !CONTAINERS.contains(ext.toLowerCase(Locale.ROOT))) {
            return;
        }
        // 同一个 hash 可能被多个活码共用，重复提交没有意义
        if (marker(file, MARKER_OK).exists() || marker(file, MARKER_FAILED).exists()) {
            return;
        }
        if (!toolsAvailable()) {
            log.warn("跳过 H.265 兼容转码：服务器上没有可用的 ffmpeg/ffprobe（{} / {}）", ffmpegPath, ffprobePath);
            return;
        }

        String name = file.getName();
        // 先计数再提交：单线程池空闲时任务可能瞬间跑完并减过一次，
        // 若反过来（先 execute 后 increment）会先读到一个负数，日志就成了「前方还有 -1 个」
        int pending = queued.incrementAndGet();
        try {
            executor.execute(() -> {
                try {
                    process(file, ext, name);
                } finally {
                    queued.decrementAndGet();
                }
            });
            if (pending > 1) {
                log.info("H.265 兼容转码已排队：{}（前方还有 {} 个）", name, pending - 1);
            }
        } catch (RejectedExecutionException e) {
            queued.decrementAndGet();
            log.warn("H.265 兼容转码队列已满，跳过 {}（不影响上传，可稍后手动处理）", name);
        }
    }

    // ---------------------------------------------------------------- 存量修复

    /**
     * 启动后扫一遍上传目录，把老版本留下的 H.265 也转掉。
     *
     * <p>为什么需要：本次改动只对「新上传」生效，线上已经存在的那些视频
     * 不会自己变好 —— 而它们恰恰是客户已经印在物料上、正在被投诉的那批。
     * 让服务器自己修，比让运维半夜敲 ffmpeg 可靠得多。
     *
     * <p>为什么要延迟：启动瞬间要跑建表、拉配置、预热字体，抢 CPU 只会让
     * 首屏更慢。等 60 秒，服务稳定了再开始。
     *
     * <p>为什么是串行：转码吃满核，串行总吞吐更高，也不会把 Web 线程饿死。
     * 扫描线程自己就是那个「第二个转码者」，不占队列。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void scanExistingVideos() {
        if (!scanOnStartup) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(60_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!toolsAvailable()) {
                return;
            }

            File dir = new File(uploadDirPath);
            sweepOrphans(dir);
            File[] files = dir.listFiles((d, n) -> {
                String lower = n.toLowerCase(Locale.ROOT);
                // 排除中间产物（xxx.mp4.h264.mp4 / xxx.mp4.fast.mp4），否则会把正在写的文件再处理一遍
                if (lower.contains(".h264.") || lower.contains(".fast.")) {
                    return false;
                }
                return CONTAINERS.stream().anyMatch(lower::endsWith);
            });
            if (files == null || files.length == 0) {
                return;
            }

            // 小的先修：客户手里几十 MB 的短视频能在几分钟内恢复，
            // 而不是排在几百 MB 的大文件后面等半小时
            java.util.Arrays.sort(files, java.util.Comparator.comparingLong(File::length));

            int fixed = 0;
            int skipped = 0;
            int seen = 0;
            for (File f : files) {
                String ext = f.getName().substring(f.getName().lastIndexOf('.')).toLowerCase(Locale.ROOT);
                if (marker(f, MARKER_OK).exists() || marker(f, MARKER_FAILED).exists()) {
                    skipped++;
                    continue;
                }
                if (!toolsAvailable()) {
                    break;
                }
                seen++;
                try {
                    if (process(f, ext, f.getName())) {
                        fixed++;
                    } else {
                        skipped++;
                    }
                } catch (RuntimeException e) {
                    skipped++;
                    log.warn("存量视频处理异常 {}: {}", f.getName(), e.getMessage());
                }
            }
            if (seen > 0) {
                log.info("存量视频兼容扫描结束：实际转码 {} 个，跳过 {} 个", fixed, skipped);
            }
        }, "video-compat-scan");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- 内部实现

    /**
     * 清掉崩溃 / 强杀留下的中间产物。
     *
     * <p>{@code xxx.mp4.h264.mp4}（转码中）、{@code xxx.mp4.fast.mp4}（faststart 中）
     * 这两类文件既没人引用，扫描又刻意跳过，只能靠这里兜底 —— 一个 200MB 的残留
     * 就顶得上好几个正常视频。只清 1 小时前的，避免误删正在处理的那一个。
     */
    private void sweepOrphans(File dir) {
        File[] orphans = dir.listFiles((d, n) -> {
            String lower = n.toLowerCase(Locale.ROOT);
            return lower.contains(".h264.") || lower.contains(".fast.");
        });
        if (orphans == null || orphans.length == 0) {
            return;
        }
        long threshold = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1);
        for (File f : orphans) {
            if (f.lastModified() >= threshold) {
                continue;
            }
            long size = f.length();
            deleteQuietly(f);
            log.info("清理转码残留：{}（{} MB）", f.getName(), size / 1024 / 1024);
        }
    }

    /** @return true 表示真的做了 H.265 → H.264 转码并替换了原文件 */
    private boolean process(File file, String ext, String name) {
        // 中间产物必须提前声明：下面的 IOException 分支（Windows 上目标文件被占用、
        // 磁盘写满、move 失败）同样要能删掉它。否则会留下一个几百 MB 的
        // xxx.mp4.h264.mp4 —— 而存量扫描又刻意跳过 .h264. 中间产物，等于永不回收。
        File out = new File(file.getParentFile(), file.getName() + ".h264" + ext);
        try {
            String codec = probeVideoCodec(file);
            if (codec == null || codec.isBlank()) {
                log.warn("读不出视频编码，跳过兼容转码：{}", name);
                return false;
            }
            if (WEB_SAFE.contains(codec)) {
                // 编码本来就兼容，只剩「索引在不在头」这一件事会影响起播。
                // moov 已在头时 fixInPlace 直接返回 true，等于只花一次 2MB 的读。
                if (mp4Faststart.fixInPlace(file, ext)) {
                    touch(marker(file, MARKER_OK));
                    log.debug("视频编码 {} 已兼容移动端，跳过：{}", codec, name);
                } else {
                    // 不打 OK 标记：下次启动扫描、或这个文件被再次上传命中时还会重试一次，
                    // 而不是永久放弃
                    log.warn("moov 前置未成功，保持原样待下次重试：{}", name);
                }
                return false;
            }
            if (!codec.startsWith("hevc") && !codec.startsWith("h265")) {
                // mpeg4 / prores 之类的老编码同样播不了，但目前只处理最常见的 HEVC，
                // 其余打标记避免反复探测
                log.info("视频编码 {} 不在处理范围，保持原样：{}", codec, name);
                touch(marker(file, MARKER_OK));
                return false;
            }

            log.info("检测到 H.265，开始转码 H.264：{}（{} MB）", name, file.length() / 1024 / 1024);
            long started = System.currentTimeMillis();

            if (!runFfmpeg(file, out)) {
                log.warn("H.265 转码失败，保留原文件：{}", name);
                deleteQuietly(out);
                touch(marker(file, MARKER_FAILED));
                return false;
            }

            // 原子替换：先写临时名，再 move 覆盖，避免有人正好在播时读到半截文件
            Files.move(out.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            touch(marker(file, MARKER_OK));
            deleteQuietly(marker(file, MARKER_FAILED));

            log.info("H.265 -> H.264 完成：{}（{} MB，耗时 {} 秒）", name,
                    file.length() / 1024 / 1024, (System.currentTimeMillis() - started) / 1000);
            return true;
        } catch (IOException e) {
            log.warn("H.265 兼容转码异常，保留原文件 {}: {}", name, e.getMessage());
            deleteQuietly(out);
            touch(marker(file, MARKER_FAILED));
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            deleteQuietly(out);
            return false;
        }
    }

    /** @return codec_name，如 {@code h264} / {@code hevc}；探测失败返回 null */
    private String probeVideoCodec(File file) {
        List<String> command = List.of(
                ffprobePath, "-v", "error",
                "-select_streams", "v:0",
                "-show_entries", "stream=codec_name",
                "-of", "default=noprint_wrappers=1:nokey=1",
                file.getAbsolutePath());
        try {
            File logFile = Files.createTempFile("probe-", ".log").toFile();
            try {
                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                pb.redirectOutput(logFile);
                Process p = pb.start();
                if (!p.waitFor(60, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    return null;
                }
                String text = Files.readString(logFile.toPath(), StandardCharsets.UTF_8).strip();
                if (p.exitValue() != 0 || text.isEmpty()) {
                    log.debug("ffprobe 失败（exit={}）：{}", p.exitValue(), text);
                    return null;
                }
                // 可能带多行（封面图等），取第一行有效值
                return text.split("\\R")[0].trim().toLowerCase(Locale.ROOT);
            } finally {
                deleteQuietly(logFile);
            }
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private boolean runFfmpeg(File in, File out) throws InterruptedException {
        List<String> command = List.of(
                ffmpegPath, "-y", "-hide_banner", "-loglevel", "error",
                "-i", in.getAbsolutePath(),
                "-map", "0:v:0",
                "-map", "0:a:0?",
                // 先缩到 1080p 再编码：4K 源如果原样输出，会被下面的 -level 4.1 标成不合规的流
                "-vf", SCALE_FILTER,
                "-c:v", "libx264",
                "-preset", preset,
                "-crf", crf,
                // 8bit 4:2:0 + High@4.1 是所有国产机型和微信内核的公共交集；
                // 10bit / 4:4:4 的 H.265 源如果不显式指定，x264 会跟着源参数走，反而播不了
                "-pix_fmt", "yuv420p",
                "-profile:v", "high",
                "-level", "4.1",
                "-c:a", "aac",
                "-b:a", "128k",
                "-ac", "2",
                "-movflags", "+faststart",
                "-f", "mp4",
                out.getAbsolutePath());

        File logFile = null;
        try {
            logFile = Files.createTempFile("transcode-", ".log").toFile();
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.redirectOutput(logFile);
            Process p = pb.start();

            if (!p.waitFor(TRANSCODE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("H.265 转码超时（{}s），保留原文件 {}", TRANSCODE_TIMEOUT_SECONDS, in.getName());
                return false;
            }
            if (p.exitValue() != 0) {
                log.warn("H.265 转码失败（exit={}）：{}", p.exitValue(), tail(logFile));
                return false;
            }
            return out.isFile() && out.length() > 0;
        } catch (IOException e) {
            log.warn("H.265 转码启动失败：{}", e.getMessage());
            return false;
        } finally {
            if (logFile != null) {
                deleteQuietly(logFile);
            }
        }
    }

    private boolean toolsAvailable() {
        Boolean cached = toolsReady;
        if (cached != null) {
            return cached;
        }
        boolean ok = canRun(ffmpegPath) && canRun(ffprobePath);
        if (ok) {
            toolsReady = Boolean.TRUE;
        }
        return ok;
    }

    private boolean canRun(String exe) {
        try {
            Process p = new ProcessBuilder(exe, "-version")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static File marker(File file, String suffix) {
        return new File(file.getParentFile(), file.getName() + suffix);
    }

    private static void touch(File f) {
        try {
            if (!f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.createNewFile();
            }
        } catch (IOException ignored) {
            // 标记写不出来最多是重复转码一次，不影响主流程
        }
    }

    private static void deleteQuietly(File f) {
        if (f != null) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static String tail(File logFile) {
        try {
            String text = Files.readString(logFile.toPath(), StandardCharsets.UTF_8).strip();
            String[] lines = text.split("\\R");
            int from = Math.max(0, lines.length - 3);
            return String.join(" | ", List.of(lines).subList(from, lines.length));
        } catch (IOException e) {
            return "";
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
