package com.qrstudio.upload;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 把 mp4 的 moov 索引挪到文件头（即 ffmpeg 的 {@code -movflags +faststart}）。
 *
 * <p><b>为什么非做不可：</b>手机拍的视频（iPhone 的 .mov 尤其如此）导出时
 * moov 通常排在 mdat <b>之后</b>，也就是文件最末尾。桌面 Chrome 会聪明地
 * 跳到末尾把索引读回来，但微信 X5 内核与相当一部分安卓浏览器不会 ——
 * 它们只会从前向后顺序下载，必须先下完整个文件才拿得到时长、分辨率、
 * 关键帧表，于是 253MB 的视频在手机上表现为「一直黑屏转圈」。
 * 换句话说，文件本身没坏、上传也没坏，坏的是「能不能边下边播」。
 *
 * <p><b>怎么判：</b>顺着 box 链走，遇到 {@code moov} 说明索引在前（不动），
 * 遇到 {@code mdat} 说明索引在后（要重封装）。只扫前 2MB，不读整个文件。
 *
 * <p><b>代价</b>：{@code -c copy} 不重编码，纯磁盘拷贝，253MB 实测几秒；
 * 且只在「首次落盘 + 需要修」时才跑一次，去重命中时直接跳过。
 * 它运行在 {@link VideoCompat} 的后台单线程队列里（{@link #fixInPlace}），
 * 不占用上传请求 —— 见该方法的注释。失败一律降级为「保留原文件」，
 * 绝不因为起播优化把一次成功的上传判死。
 */
@Slf4j
@Component
public class Mp4Faststart {

    /** 需要处理的容器。webm/mkv 的索引结构不同（且本身就是流式友好），不在此列 */
    private static final Set<String> CONTAINERS = Set.of(".mp4", ".m4v", ".mov");

    /** box 链扫描上限：正常 mp4 的 moov/ftyp 都在头部几十 KB 内 */
    private static final long SCAN_LIMIT = 2L * 1024 * 1024;

    /**
     * 重封装超时。
     *
     * <p>比 GIF 的 90 秒宽：这里要读+写一整个 500MB 文件，机械盘上确实可能慢。
     * 但也必须有个上界 —— 卡死的 ffmpeg 会一直占着后台那条单线程队列，
     * 后面排队的视频就永远轮不到（上传本身已经返回，不受影响）。
     */
    private static final long TIMEOUT_SECONDS = 180;

    /** 与 GIF 共用同一个配置项：容器里是 /usr/bin/ffmpeg，本机走 PATH */
    @Value("${app.gif.ffmpeg:ffmpeg}")
    private String ffmpegPath = "ffmpeg";

    /** 只缓存「可用」，不可用不缓存 —— 装好 ffmpeg 后无需重启即可恢复 */
    private volatile Boolean ffmpegReady;

    public boolean supports(String ext) {
        return ext != null && CONTAINERS.contains(ext.toLowerCase(Locale.ROOT));
    }

    /**
     * moov 是否已经在 mdat 之前（已经能边下边播）。
     *
     * <p>结构异常（size 字段不合理、读不进去）时统一返回 {@code true}：
     * 看不懂的文件就别动它，保持原样比冒险重封装安全。
     */
    public boolean moovAtFront(File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long pos = 0;
            while (pos + 8 <= length && pos < SCAN_LIMIT) {
                raf.seek(pos);
                long size = raf.readInt() & 0xFFFF_FFFFL;
                byte[] typeBytes = new byte[4];
                raf.readFully(typeBytes);
                String type = new String(typeBytes, StandardCharsets.US_ASCII);

                if ("moov".equals(type)) {
                    return true;
                }
                if ("mdat".equals(type)) {
                    return false;
                }
                if (size == 1) {
                    // 64 位 largesize：紧跟在 type 后面的 8 字节
                    size = raf.readLong();
                    if (size < 16) {
                        return true;
                    }
                } else if (size < 8) {
                    // size=0 表示「一直到文件末尾」，其余都是非法值
                    return true;
                }
                pos += size;
            }
            return true;
        } catch (IOException e) {
            log.debug("读取 mp4 box 结构失败，按已优化处理 {}: {}", file.getName(), e.getMessage());
            return true;
        }
    }

    /**
     * 重封装一份 moov 前置的副本。
     *
     * @param ext 原始文件的扩展名（含点，如 {@code .mp4}）。
     *            <b>不能从 source 的文件名推</b>：合并阶段的临时文件叫 {@code up-xxx.part}，
     *            推出来的扩展名是 {@code .part}，ffmpeg 会报 "Error initializing the muxer"。
     * @return 新文件；ffmpeg 不可用或失败时返回 {@code null}，调用方应继续使用原文件
     */
    public File rewrite(File source, File dir, String ext) {
        if (!ffmpegAvailable()) {
            log.warn("跳过 faststart：服务器上没有可用的 ffmpeg（{}）", ffmpegPath);
            return null;
        }

        String name = source.getName();
        // 输出必须带真实容器扩展名，否则 ffmpeg 认不出来
        File out = new File(dir, name + ".fast" + ext);
        List<String> command = List.of(
                ffmpegPath, "-y", "-hide_banner", "-loglevel", "error",
                "-i", source.getAbsolutePath(),
                "-c", "copy",
                "-movflags", "+faststart",
                out.getAbsolutePath());

        File logFile = null;
        try {
            logFile = Files.createTempFile("faststart-", ".log").toFile();
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.redirectOutput(logFile);
            Process process = pb.start();

            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.warn("faststart 超时（{}s），保留原文件 {}", TIMEOUT_SECONDS, name);
                deleteQuietly(out);
                return null;
            }
            if (process.exitValue() != 0) {
                log.warn("faststart 失败（exit={}）：{}", process.exitValue(), tail(logFile));
                deleteQuietly(out);
                return null;
            }
            if (!out.isFile() || out.length() == 0) {
                log.warn("faststart 没有产出文件，保留原文件 {}", name);
                deleteQuietly(out);
                return null;
            }
            log.info("moov 已前置：{}（{} -> {} 字节）", name, source.length(), out.length());
            return out;
        } catch (IOException e) {
            log.warn("faststart 启动失败，保留原文件 {}: {}", name, e.getMessage());
            deleteQuietly(out);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            deleteQuietly(out);
            return null;
        } finally {
            if (logFile != null) {
                deleteQuietly(logFile);
            }
        }
    }

    /**
     * 原地把 moov 挪到文件头（后台后处理用）。
     *
     * <p><b>为什么是「后台」：</b>重封装是 {@code -c copy}，不重编码，200MB 大约一两秒；
     * 但它要读完整份再写一份，磁盘忙的时候可能拖到几十秒。以前它挂在 {@code complete}
     * 请求里同步做，而这个请求要过 Cloudflare —— 源站 100 秒没响应就是 524，
     * 客户端随即重试 complete，一次已经成功的上传反而被放大成失败。
     * 现在落盘即返回，修复交给 {@link VideoCompat} 的单线程队列原地做，URL 不变。
     *
     * @return {@code true} 表示「文件现在已经是可边下边播的状态」，
     *         包括本来就不需要处理的情况（moov 已在头、或不是 mp4 容器）；
     *         {@code false} 表示这次没修成，调用方应保留原文件且<b>不要</b>打「已完成」标记，
     *         这样下次扫描还能重试。
     */
    public boolean fixInPlace(File file, String ext) {
        if (!supports(ext)) {
            return true;
        }
        if (moovAtFront(file)) {
            return true;
        }
        File fixed = rewrite(file, file.getParentFile(), ext);
        if (fixed == null) {
            return false;
        }
        try {
            // 必须原地覆盖：文件名是内容哈希，URL 已经写进数据库和印出去的二维码，
            // 换名字等于让所有已派发的码失效
            Files.move(fixed.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            log.warn("faststart 覆盖原文件失败 {}: {}", file.getName(), e.getMessage());
            deleteQuietly(fixed);
            return false;
        }
    }

    private boolean ffmpegAvailable() {
        Boolean cached = ffmpegReady;
        if (cached != null) {
            return cached;
        }
        try {
            Process p = new ProcessBuilder(ffmpegPath, "-version")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            boolean ok = p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
            if (ok) {
                ffmpegReady = Boolean.TRUE;
            }
            return ok;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String tail(File logFile) {
        try {
            String text = Files.readString(logFile.toPath(), StandardCharsets.UTF_8).strip();
            String[] lines = text.split("\n");
            int from = Math.max(0, lines.length - 3);
            return String.join(" | ", List.of(lines).subList(from, lines.length));
        } catch (IOException e) {
            return "";
        }
    }

    private static void deleteQuietly(File f) {
        if (f != null) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
