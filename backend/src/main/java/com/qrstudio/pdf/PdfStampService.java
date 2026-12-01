package com.qrstudio.pdf;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.qrstudio.entity.DynamicQr;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.util.Matrix;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 把「扫码查看这份文档」的二维码画进 PDF 页面里（B2：预览与下载用同一份字节）。
 *
 * <p><b>为什么不是在上传时就盖</b>：盖什么码取决于 {@code shortCode}，
 * 而 {@code shortCode} 要等 {@code dynamic_qrs} 落库才生成；上传发生在更早一步。
 * 因此盖章只能延后到「有人来取这份 PDF」的那一刻。
 *
 * <p><b>为什么不是直接改原文件</b>：上传目录里文件名 = 内容 SHA-256，且全局去重 ——
 * 同一份白皮书被 A、B 两个活码引用是常态。原地盖章会让 A 码的文档上印着 B 码。
 * 所以产物必须是**按活码派生的独立文件**，并且放在 {@code data/pdf-stamp/}
 * 而不是 {@code data/uploads/}：后者是「原件仓库」，
 * {@link com.qrstudio.service.QrPurgeService} 按引用计数决定能不能删，
 * 把派生缓存混进去会让删除判断失去意义。这里是纯缓存，删了能重建。
 *
 * <p><b>缓存键</b>= 原文件 + 版式 + 二维码内容（公网域名 + shortCode）。
 * 任何一项变化都会生成新文件、URL 里的 {@code ?v=} 也随之变化，
 * 所以 Cloudflare / 浏览器可以放心长缓存。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PdfStampService {

    private static final double PT_PER_MM = 72.0 / 25.4;
    /**
     * 25mm 在 300dpi 下约 295px。这里给 1024px：印刷放大到 60mm 仍然锐利，
     * 而且矢量印刷靠的是图片密度不是 PDF 里的像素数，1024 只多几十 KB。
     */
    private static final int QR_PIXELS = 1024;

    /**
     * 超过这个体积不做盖章，直接发原件。
     *
     * <p>PDFBox 要把整个文档读进堆里才能改写；一个 300MB 的扫描件很容易把容器
     * 直接 OOM 掉 —— 那是整站不可用，比「这份文档没有码」严重得多。
     * 正常的标书 / 白皮书都在 20MB 以内，这个闸门碰不到。
     */
    private static final long MAX_SOURCE_BYTES = 100L * 1024 * 1024;

    /** A4 短边（210mm）的 pt 值，用来判断「这张纸比 A4 大多少倍」 */
    private static final double A4_SHORT_SIDE_PT = 210 * PT_PER_MM;

    /**
     * 页面放大系数上限。
     *
     * <p>超过 4 倍 A4 就不是「纸」而是海报 / 工程图了，再等比放大会让码占掉半页。
     */
    private static final double MAX_PAGE_SCALE = 4.0;

    /**
     * 盖章几何版本。改动「码画在哪、画多大」的任何计算后 +1：
     * 它进缓存键，旧版本产物自动作废，否则用户清缓存前看到的还是老位置。
     */
    private static final int GEOMETRY_VERSION = 2;

    private final ObjectMapper objectMapper;

    @Value("${app.upload.dir:data/uploads}")
    private String uploadDirPath;

    @Value("${app.pdf-stamp.dir:data/pdf-stamp}")
    private String stampDirPath;

    /** 印在纸上的码必须是绝对地址。不能从请求头推导：Next 的 /api 反代会改写 Host。 */
    @Value("${app.pdf-stamp.public-base-url:}")
    private String publicBaseUrl;

    /** 同一个缓存键只允许一个线程生成，避免两个用户同时扫码时写出半截文件 */
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    /** prepare() 的返回：要发出去的文件 + 缓存校验值 + 是否是盖章版 + 下载时的文件名 */
    public record Prepared(File file, String etag, boolean stamped, String downloadName) {
    }

    @PostConstruct
    void init() {
        try {
            Files.createDirectories(Path.of(stampDirPath));
        } catch (IOException e) {
            log.warn("PDF 盖章缓存目录创建失败（功能降级为不盖章）：{}", e.getMessage());
        }
    }

    /** 版式配置；没开盖章、或这条活码不是 PDF，返回 null */
    public PdfStampLayout layoutOf(DynamicQr qr) {
        if (qr == null || !"pdf".equals(qr.getContentType())) {
            return null;
        }
        try {
            String raw = qr.getStyleConfig();
            if (raw == null || raw.isBlank()) {
                return null;
            }
            JsonNode style = objectMapper.readTree(raw);
            return PdfStampLayout.from(style);
        } catch (Exception e) {
            // style_config 是用户设备上写进库的 JSON，脏数据不能把扫码打成 500
            log.warn("style_config 解析失败，跳过盖章（shortCode={}）：{}", qr.getShortCode(), e.getMessage());
            return null;
        }
    }

    /**
     * 落地页要用的地址（相对路径，同源）。
     *
     * <p>返回 null 表示不盖章，调用方应回退到原文件地址。
     */
    public String urlFor(DynamicQr qr) {
        PdfStampLayout layout = layoutOf(qr);
        if (layout == null) {
            return null;
        }
        Source source = resolveSource(qr);
        if (source == null) {
            return null;
        }
        String version = version(layout, source);
        return "/api/qr/" + qr.getShortCode() + "/doc.pdf?v=" + version;
    }

    /**
     * 取这次请求真正要发送的文件。任何失败都退回原件 ——
     * 「这份 PDF 没有码」是可以接受的降级，「扫码打不开文档」不是。
     */
    public Prepared prepare(DynamicQr qr) {
        Source source = resolveSource(qr);
        if (source == null) {
            return null;
        }
        PdfStampLayout layout = layoutOf(qr);
        if (layout == null) {
            return new Prepared(source.file(), DigestUtils.sha256Hex(source.name()), false,
                    downloadName(source));
        }
        if (source.file().length() > MAX_SOURCE_BYTES) {
            log.warn("PDF 体积 {} MB 超过盖章上限，直接发原件：{}",
                    source.file().length() / 1024 / 1024, source.name());
            return new Prepared(source.file(), DigestUtils.sha256Hex(source.name()), false,
                    downloadName(source));
        }

        String version = version(layout, source);
        File target = new File(stampDirPath, qr.getShortCode() + "-" + version + ".pdf");
        if (target.isFile() && target.length() > 0) {
            touchIfStale(target);
            return new Prepared(target, version, true, downloadName(source));
        }

        ReentrantLock lock = locks.computeIfAbsent(target.getName(), k -> new ReentrantLock());
        lock.lock();
        try {
            if (target.isFile() && target.length() > 0) {
                return new Prepared(target, version, true, downloadName(source));
            }
            // 临时名带随机后缀：即使锁出现了「两个线程各拿一把」的极端情况，
            // 也不会两路同时写同一个 .tmp 把对方写坏。原子 move 保证读到的要么没有、要么完整。
            File tmp = new File(target.getParentFile(),
                    target.getName() + "." + java.util.UUID.randomUUID().toString().substring(0, 8) + ".tmp");
            try {
                generate(source, tmp, qr.getShortCode(), layout);
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicFailed) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                log.info("PDF 盖章完成：{}（{}，{} mm，{}）", target.getName(),
                        layout.allPages() ? "全部页" : "首页",
                        Math.round(layout.widthMm()), layout.preset());
                return new Prepared(target, version, true, downloadName(source));
            } catch (Exception e) {
                Files.deleteIfExists(tmp.toPath());
                log.warn("PDF 盖章失败，本次改为发原件（{}）：{}", source.name(), e.getMessage());
                return new Prepared(source.file(), DigestUtils.sha256Hex(source.name()), false,
                        downloadName(source));
            }
        } catch (IOException e) {
            return new Prepared(source.file(), DigestUtils.sha256Hex(source.name()), false,
                    downloadName(source));
        } finally {
            lock.unlock();
            // 用完就摘掉锁对象，否则每个版本都会在 map 里留一个永久节点
            locks.remove(target.getName(), lock);
        }
    }

    // ------------------------------------------------------------------ 落盘

    private void generate(Source source, File out, String shortCode, PdfStampLayout layout)
            throws IOException, WriterException {
        String content = qrContent(shortCode);
        // PDFBox 3 的 loadPDF(File) 是文件背衬的随机读（RandomAccessReadBufferedFile），
        // 原文件不会整块进堆；3.0 起的 StreamCache 只影响解析出来的对象缓存。
        try (PDDocument doc = Loader.loadPDF(source.file())) {
            if (doc.isEncrypted()) {
                // 只读口令的加密 PDF 也能 load，但再 save 会带上加密字典，读端行为不确定；
                // 直接放弃盖章，发原件
                throw new IOException("加密 PDF 不做盖章");
            }
            PDImageXObject image = LosslessFactory.createFromImage(doc, renderQr(content));
            int total = layout.allPages() ? doc.getNumberOfPages() : 1;
            for (int i = 0; i < total; i++) {
                stamp(doc, doc.getPage(i), image, layout);
            }
            doc.save(out);
        }
    }

    /** ZXing 出图：H 级纠错 + 4 模块静区（太小会在印刷色差里扫不出） */
    private BufferedImage renderQr(String content) throws WriterException {
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.H);
        hints.put(EncodeHintType.MARGIN, 4);
        BitMatrix matrix = new MultiFormatWriter()
                .encode(content, BarcodeFormat.QR_CODE, QR_PIXELS, QR_PIXELS, hints);

        int w = matrix.getWidth();
        int h = matrix.getHeight();
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                image.setRGB(x, y, matrix.get(x, y) ? 0x000000 : 0xFFFFFF);
            }
        }
        return image;
    }

    /**
     * 把码画到一页上。
     *
     * <p>坐标要过两道关，缺一个就会盖歪：
     * <ul>
     *   <li><b>CropBox</b>：印刷件常见 MediaBox 带出血、CropBox 才是可视区。
     *       「右上角」是按 CropBox 算的，直接用 MediaBox 会偏出几十 pt。</li>
     *   <li><b>页面旋转</b>：横版扫描件多半是 <code>/Rotate 90</code>。
     *       只按页面宽高算会得到一张侧躺的码。</li>
     * </ul>
     *
     * <p>做法是先把目标矩形算在「视觉坐标」（原点左下、y 向上、与用户看到的一致），
     * 再用一个变换矩阵把「码的局部坐标」映射到页面用户空间：
     * 局部 +x 要落到视觉的向右方向，局部 +y 落到视觉的向上方向。
     * 这样无论页面怎么转，码在屏幕上都是正的，也不会超出可视区。
     */
    private void stamp(PDDocument doc, PDPage page, PDImageXObject image, PdfStampLayout layout)
            throws IOException {
        PDRectangle crop = page.getCropBox();
        float llx = crop.getLowerLeftX();
        float lly = crop.getLowerLeftY();
        float pageW = crop.getWidth();
        float pageH = crop.getHeight();

        int rotation = normalizeRotation(page.getRotation());
        boolean swapped = rotation == 90 || rotation == 270;
        // 视觉宽高：转 90/270 时宽高互换
        float vw = swapped ? pageH : pageW;
        float vh = swapped ? pageW : pageH;

        /*
         * 页面放大系数。
         *
         * 面板里的 mm 是「A4 上的 mm」：25mm 码在 A4 上占短边 12%，扫出来、打出来都刚好。
         * 但扫描件 / 工程导出常把页面做成像素当 pt —— 一页 A4 扫描存成 2264×3172pt
         * （≈798×1119mm）。这时固定 25mm 只占短边 3%，10mm 内边距缩到屏幕上一两个像素，
         * 看着就是「码贴在右边缘上」。
         *
         * 所以按短边的比值等比放大：这类页面放大 3.8 倍后，屏幕上和 A4 原稿长得一样，
         * 打印时不管缩放到哪种纸张，印出来的仍是 25mm / 10mm。
         */
        float pageScale = (float) Math.max(1.0,
                Math.min(MAX_PAGE_SCALE, Math.min(vw, vh) / A4_SHORT_SIDE_PT));

        float size = (float) (layout.widthMm() * PT_PER_MM * pageScale);
        // 页面小到放不下时按比例的 60% 收，宁可小一点也不能盖住整页正文
        size = Math.min(size, Math.min(vw, vh) * 0.6f);

        float[] point = visualOrigin(layout, vw, vh, size, pageScale);
        float vx = point[0];
        float vy = point[1];

        // 视觉 → 页面用户空间（推导见类注释）
        float a;
        float b;
        float c;
        float d;
        float e;
        float f;
        switch (rotation) {
            case 90 -> {
                a = 0;
                b = 1;
                c = -1;
                d = 0;
                e = pageW - vy;
                f = vx;
            }
            case 180 -> {
                a = -1;
                b = 0;
                c = 0;
                d = -1;
                e = pageW - vx;
                f = pageH - vy;
            }
            case 270 -> {
                a = 0;
                b = -1;
                c = 1;
                d = 0;
                e = vy;
                f = pageH - vx;
            }
            default -> {
                a = 1;
                b = 0;
                c = 0;
                d = 1;
                e = vx;
                f = vy;
            }
        }

        PDPageContentStream cs = new PDPageContentStream(doc, page, AppendMode.APPEND, true, true);
        try {
            cs.saveGraphicsState();
            cs.transform(new Matrix(a, b, c, d, e + llx, f + lly));
            // 先铺一块白：页面上可能是深色底图或照片，白底 + 静区是能扫出来的前提
            cs.setNonStrokingColor(java.awt.Color.WHITE);
            cs.addRect(0, 0, size, size);
            cs.fill();
            cs.drawImage(image, 0, 0, size, size);
            cs.restoreGraphicsState();
        } finally {
            cs.close();
        }
    }

    /**
     * 视觉坐标下的左下角（原点左下、y 向上）。
     * 预设位用固定 10mm 内边距；自定义用「距左上角的 mm」，与用户填的一致。
     *
     * @param scale 页面放大系数（见 {@link #stamp} 里的说明）。所有 mm 都乘它，
     *              保证大页面上的留白与 A4 原稿比例一致 —— 否则「10mm 边距」
     *              在一张 800mm 宽的扫描页上等于贴边。
     */
    private float[] visualOrigin(PdfStampLayout layout, float vw, float vh, float size, float scale) {
        float margin = (float) (PdfStampLayout.PRESET_MARGIN_MM * PT_PER_MM * scale);
        float x;
        float y; // 视觉坐标（y 向上）下的下边
        switch (layout.preset()) {
            case TOP_LEFT -> {
                x = margin;
                y = vh - margin - size;
            }
            case TOP_CENTER -> {
                x = (vw - size) / 2f;
                y = vh - margin - size;
            }
            case TOP_RIGHT -> {
                x = vw - margin - size;
                y = vh - margin - size;
            }
            case MIDDLE_LEFT -> {
                x = margin;
                y = (vh - size) / 2f;
            }
            case MIDDLE_RIGHT -> {
                x = vw - margin - size;
                y = (vh - size) / 2f;
            }
            case BOTTOM_LEFT -> {
                x = margin;
                y = margin;
            }
            case BOTTOM_CENTER -> {
                x = (vw - size) / 2f;
                y = margin;
            }
            case BOTTOM_RIGHT -> {
                x = vw - margin - size;
                y = margin;
            }
            default -> {
                // 自定义：offsetY 是从页面顶部往下量的
                x = (float) (layout.offsetXMm() * PT_PER_MM * scale);
                y = vh - (float) (layout.offsetYMm() * PT_PER_MM * scale) - size;
            }
        }
        x = Math.max(0, Math.min(x, vw - size));
        y = Math.max(0, Math.min(y, vh - size));
        return new float[]{x, y};
    }

    private static int normalizeRotation(int rotation) {
        int r = ((rotation % 360) + 360) % 360;
        // 非 90 的整数倍（手改过的 PDF 偶尔有）按不旋转处理，至少不会盖到页面外
        return r % 90 == 0 ? r : 0;
    }

    // ------------------------------------------------------------------ 杂项

    private String qrContent(String shortCode) {
        String base = publicBaseUrl == null ? "" : publicBaseUrl.trim().replaceAll("/+$", "");
        if (base.isEmpty()) {
            // 没配公网域名时退回相对路径：印出来不能用，但至少本地调试不会崩
            log.warn("未配置 app.pdf-stamp.public-base-url，盖出来的码只指向 {}", shortCode);
            return "/q/" + shortCode;
        }
        return base + "/q/" + shortCode;
    }

    private String version(PdfStampLayout layout, Source source) {
        String seed = GEOMETRY_VERSION + "|" + qrContent(source.shortCode()) + "|"
                + layout.versionSeed() + "|" + source.name();
        return DigestUtils.sha256Hex(seed).substring(0, 12);
    }

    /**
     * 下载时给浏览器的文件名。
     *
     * <p>不能用 {@code source.name()} —— 那是磁盘上的 SHA-256 文件名，
     * 用户存下来得到一串 64 位十六进制。要的是上传时的原名。
     *
     * <p>清洗是必须的：这个值来自用户设备的 {@code media_urls}，
     * 里面可能有 {@code /}、引号、控制字符；直接拼进 {@code Content-Disposition}
     * 轻则文件名错乱，重则能注入额外的响应头。
     */
    private String downloadName(Source source) {
        String raw = source.displayName() == null ? "" : source.displayName().trim();
        String name = raw.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t\\u0000-\\u001f]", "_").trim();
        if (name.isEmpty()) {
            name = "document-" + source.shortCode();
        }
        if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
            name = name + ".pdf";
        }
        // 留出 .pdf 与去重后缀的余量，避免某些系统 255 字节上限截断
        if (name.length() > 80) {
            name = name.substring(0, 76) + ".pdf";
        }
        return name;
    }

    private void touchIfStale(File file) {
        long now = System.currentTimeMillis();
        if (now - file.lastModified() > 24L * 3600 * 1000) {
            // 刷新 mtime，让清理任务按「最后被访问」而不是「生成时间」淘汰
            if (!file.setLastModified(now)) {
                log.debug("刷新盖章缓存时间戳失败：{}", file.getName());
            }
        }
    }

    /** 一份源 PDF：磁盘文件 + 逻辑文件名（决定缓存键）+ shortCode + 上传时的原名（决定下载名） */
    private record Source(File file, String name, String shortCode, String displayName) {
    }

    private Source resolveSource(DynamicQr qr) {
        try {
            String raw = qr.getMediaUrls();
            if (raw == null || raw.isBlank()) {
                return null;
            }
            JsonNode array = objectMapper.readTree(raw);
            if (!array.isArray()) {
                return null;
            }
            for (JsonNode item : array) {
                String url = item.path("url").asText("");
                String type = item.path("type").asText("");
                boolean pdf = url.toLowerCase().endsWith(".pdf") || "application/pdf".equalsIgnoreCase(type);
                if (!pdf) {
                    continue;
                }
                String name = url.substring(url.lastIndexOf('/') + 1);
                // 只认自己上传目录里的单层文件名：media_urls 是用户设备写进库的，
                // 出现 ../ 或绝对路径一律拒绝，避免盖章服务变成任意文件读取器
                if (name.isEmpty() || name.contains("..") || name.contains("/") || name.contains("\\")) {
                    return null;
                }
                File file = new File(uploadDirPath, name);
                String displayName = item.path("name").asText("");
                return file.isFile() ? new Source(file, name, qr.getShortCode(), displayName) : null;
            }
        } catch (Exception e) {
            log.warn("media_urls 解析失败，跳过盖章（shortCode={}）：{}", qr.getShortCode(), e.getMessage());
        }
        return null;
    }
}
