package com.qrstudio.gif;

import com.qrstudio.common.UserContext;
import com.qrstudio.entity.Order;
import com.qrstudio.mapper.OrderMapper;
import com.qrstudio.service.PricingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.DigestUtils;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * GIF 导出的编排层：预检、订单校验、回退、体积控制、落盘。
 *
 * <p>把「跑一次渲染」交给 {@link GifRenderService}，这里只负责决策 ——
 * 要不要再跑一次、跑之前该改哪个参数、跑完能不能交付。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GifExportService {

    /** 单次生成的并发上限：一个请求要吃 6~8s CPU 和 60MB 临时磁盘 */
    private static final int GENERATE_SLOTS = 2;
    /** 预检轻得多，但也不能放任刷 */
    private static final int PRECHECK_SLOTS = 3;

    /**
     * 压体积时画布的下限。
     *
     * <p>再小就不是「省体积」而是「毁可扫性」了：800→512 已经把 320px 的码缩到 205px，
     * 再往下密集码必挂。超了就在结果里说明，不硬压。
     */
    private static final int MIN_CANVAS = 512;

    private static final long MB = 1024L * 1024L;

    /**
     * 二维码源图解码的目标边长。
     *
     * <p>画布最大 1080 时 {@code qrPixels()} 最大 756，1200 留了足够余量；
     * 而用户随手拍/截的二维码常有 2000~3000px，整图解码只是白占内存。
     */
    private static final int QR_SOURCE_SIDE = 1200;

    /**
     * 二维码边长的上限（800 基准下的 px），与 {@link GifOptions#normalize()} 的夹取区间一致。
     *
     * <p>probe 往上放码时不能越过它 —— 越过了 normalize 也会拉回来，
     * 结果是「建议值」和「实际生效值」不一致。
     */
    private static final int QR_SIZE_MAX = 560;

    private final GifRenderService renderService;
    private final QrScanVerifier verifier;
    private final OrderMapper orderMapper;
    private final PricingService pricingService;

    @Value("${app.upload.dir:data/uploads}")
    private String uploadDirPath;

    private final Semaphore generateSlots = new Semaphore(GENERATE_SLOTS, true);
    private final Semaphore precheckSlots = new Semaphore(PRECHECK_SLOTS, true);

    public record Suggestion(double cornerMult, double qrOpacity, int qrSize) {
    }

    public record PrecheckResult(boolean ok, String reason, Suggestion suggestion, long millis) {
    }

    public record GenerateResult(String url, Map<String, Object> meta, Map<String, Boolean> scanCheck) {
    }

    // ------------------------------------------------------------------
    // 预检
    // ------------------------------------------------------------------

    /**
     * 只渲染末帧，快速判断当前参数能不能扫出来。
     *
     * <p><b>前端已经不再调它</b>：曾经的流程是「预检不过就拦住、给建议值、让用户改完再点」，
     * 实测这是一次明显的流失点 —— 用户点一次没拿到文件，多半以为坏了。
     * 现在生成不再被可扫性拦住，预检只在排查线上「这份素材到底能不能扫」时手调接口用，
     * 也留给以后可能加的「先检测一下」按钮。
     */
    public PrecheckResult precheck(GifOptions options) {
        if (!precheckSlots.tryAcquire()) {
            throw new GifException(429, "当前预览请求较多，请稍后再试");
        }
        long start = System.currentTimeMillis();
        try {
            GifOptions opts = options.normalize();
            BufferedImage bg = readImage(opts.getBackgroundUrl(), "底图", backgroundSide(opts));
            BufferedImage qr = readImage(opts.getQrUrl(), "二维码图片", QR_SOURCE_SIDE);
            requireDecodableQr(qr);

            QrScanVerifier.Report report = renderLastFrame(opts, bg, qr);
            if (report.allPass()) {
                return new PrecheckResult(true, null, null, System.currentTimeMillis() - start);
            }

            // 底图本身就是一张二维码（或里面印着一张码）：两张码叠在一起，
            // 扫码器只会认出其中一张，参数怎么调都救不回来，必须单独把话说清楚 ——
            // 否则用户会对着「四角定位图案过淡」反复调参数，调到上限也还是这句话。
            //
            // 判据放在 nativeOk == false 之后：底图里带个小码、主体仍是照片时，
            // 合成后照样能扫，不该误报。这一步也就多一次 ZXing 解码，只在失败路径上跑。
            if (!report.nativeOk() && verifier.decodable(bg)) {
                return new PrecheckResult(false,
                        "底图里已经有一张二维码，两张码叠在一起扫码时只会认出其中一张，请换一张照片或插画作底图",
                        null, System.currentTimeMillis() - start);
            }

            Suggestion suggestion = probe(opts, bg, qr);
            return new PrecheckResult(false, report.reason(), suggestion, System.currentTimeMillis() - start);
        } finally {
            precheckSlots.release();
        }
    }

    private QrScanVerifier.Report renderLastFrame(GifOptions opts, BufferedImage bg, BufferedImage qr) {
        FrameComposer composer = new FrameComposer(opts, bg, qr);
        BufferedImage last = composer.frame(composer.totalFrames() - 1);
        return verifier.verify(last);
    }

    /**
     * 探测一个能过的档位。
     *
     * <p>顺序与回退顺序一致：先抬四角系数（对画面观感影响最小，只是定位图案稍实一点），
     * 再抬整体不透明度（会让二维码更显眼），最后才放大二维码（会破坏构图）。
     */
    private Suggestion probe(GifOptions opts, BufferedImage bg, BufferedImage qr) {
        double[][] tiers = {
                {Math.min(1.0, opts.getCornerMult() + 0.25), opts.getQrOpacity()},
                {0.80, Math.min(1.0, opts.getQrOpacity() + 0.15)},
                {1.00, Math.min(1.0, opts.getQrOpacity() + 0.30)},
        };
        for (double[] tier : tiers) {
            GifOptions trial = opts.copy();
            trial.setCornerMult(tier[0]);
            trial.setQrOpacity(tier[1]);
            if (renderLastFrame(trial, bg, qr).allPass()) {
                return new Suggestion(round2(tier[0]), round2(tier[1]), trial.getQrSize());
            }
        }

        // 三档颜色都救不回来，就动构图：放大二维码。
        //
        // 这一档必须存在。密集码（微信个人码、长链接生成的码）在 320px 上单模块只有 5~6px，
        // 缩到 640/480 再糊一遍就散了 —— 颜色抬到顶（1.0/1.0）都过不了，放大到 400 就能过。
        // 以前这里直接 return null，于是预检永远给不出建议值；当年前端有一张依赖它的
        // 「一键应用建议值」提示卡，用户就被卡在一个没有任何出路的状态里
        // （那张卡已随「导出不拦截」撤掉，probe 现在只服务诊断接口）。
        int base = opts.getQrSize();
        for (int bump : new int[]{40, 80, 120}) {
            int size = Math.min(QR_SIZE_MAX, base + bump);
            if (size <= base) {
                break;
            }
            GifOptions trial = opts.copy();
            trial.setCornerMult(1.0);
            trial.setQrOpacity(1.0);
            trial.setQrSize(size);
            if (renderLastFrame(trial, bg, qr).allPass()) {
                return new Suggestion(1.0, 1.0, size);
            }
            if (size >= QR_SIZE_MAX) {
                break;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 生成
    // ------------------------------------------------------------------

    public GenerateResult generate(GifOptions options, UserContext.CurrentUser user) {
        boolean acquired;
        try {
            acquired = generateSlots.tryAcquire(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GifException(429, "生成被中断，请重试");
        }
        if (!acquired) {
            throw new GifException(429, "当前生成任务较多，请稍后重试（不会重复扣费）");
        }
        try {
            GifOptions opts = options.normalize();

            // 先问编码器在不在：ffmpeg 缺失时预检是能过的（预检不编码），
            // 不前置检查的话用户会先付钱、再等 5 秒、然后拿到一句 CreateProcess error。
            renderService.requireEncoder();

            Order order = resolveOrder(opts.getOrderId(), user);
            if (order != null && order.getResultUrl() != null && !order.getResultUrl().isBlank()) {
                // 同一笔订单重复请求：直接给回上次的文件，不重渲、不二次收费
                return cachedResult(order);
            }

            BufferedImage bg = readImage(opts.getBackgroundUrl(), "底图", backgroundSide(opts));
            BufferedImage qr = readImage(opts.getQrUrl(), "二维码图片", QR_SOURCE_SIDE);
            requireDecodableQr(qr);

            Path outFile = outputFile(order, opts);
            Files.createDirectories(outFile.getParent());

            /*
             * 单帧探路，把「要不要调参数」放在整片渲染之前判断。
             *
             * 一次整片渲染约 10s（117 帧 + 一次编码），而判断一帧只要 0.3s。
             * 旧流程是「先渲一遍，不行再改参数重渲」，扫不出来的素材等于白渲一次；
             * 现在先用一帧看结论，够就原样渲，不够就带着新参数渲 —— 全程只渲一次。
             */
            String presetNote = null;
            if (!renderLastFrame(opts, bg, qr).allPass()) {
                Suggestion fixed = probe(opts, bg, qr);
                if (fixed != null) {
                    opts.setCornerMult(fixed.cornerMult());
                    opts.setQrOpacity(fixed.qrOpacity());
                    opts.setQrSize(fixed.qrSize());
                    presetNote = "可扫性预判未过，已自动改用：四角 " + round2(fixed.cornerMult())
                            + " / 浓度 " + Math.round(fixed.qrOpacity() * 100)
                            + "% / 边长 " + fixed.qrSize();
                    log.info("GIF {}", presetNote);
                }
            }

            Attempt attempt = renderWithFallback(opts, bg, qr, outFile, presetNote);

            boolean scanPassed = attempt.outcome().report().allPass();
            if (!scanPassed) {
                /*
                 * 扫不出来不再拦。
                 *
                 * 旧行为是删掉产物、抛 422、让用户「按建议调整后重试」——用户点一次没拿到文件，
                 * 还得回参数面板改一遍再点一次，很多人到这一步就以为是坏了。
                 * 现在照常交付，把结论写进 warnings，由结果卡标红说明。
                 *
                 * 代价是「按当前参数确实可能扫不出来」，所以订单**不核销**：
                 * 这次产出不达标，用户改完参数还能免费再生成一次。
                 */
                attempt.warnings().add("可扫性校验未通过：" + attempt.outcome().report().reason()
                        + "。文件已按当前参数导出，建议放大二维码或提高浓度后重新生成（本次不扣费）。");
                log.info("GIF 可扫性未通过但已交付：{}", attempt.outcome().report().reason());
            }

            // 只有达标才核销；不达标的单留在 paid，用户改参数后可免费重来
            if (scanPassed) {
                commitOrder(order, outFile);
            }

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("width", attempt.outcome().outputSize());
            meta.put("height", attempt.outcome().outputSize());
            meta.put("fps", GifOptions.FPS);
            meta.put("frames", attempt.outcome().frames());
            meta.put("duration", round2(attempt.outcome().frames() / (double) GifOptions.FPS));
            meta.put("bytes", attempt.outcome().bytes());
            meta.put("qrBox", attempt.outcome().qrBox());
            // 用产物里量出来的实际边长，而不是拿用户输入再乘一遍：
            // 压画布之后 qrPixels 会跟着缩，报原值会和文件里看到的对不上
            meta.put("qrSize", attempt.outcome().qrBox()[2]);
            meta.put("qrOpacity", round2(opts.getQrOpacity()));
            meta.put("cornerMult", round2(opts.getCornerMult()));
            meta.put("blur", round2(opts.blurRadius()));
            meta.put("attempts", attempt.log());
            meta.put("warnings", attempt.warnings());
            meta.put("scanOk", scanPassed);
            meta.put("renderMillis", attempt.outcome().renderMillis());

            return new GenerateResult("/uploads/gif/" + outFile.getFileName(), meta,
                    attempt.outcome().report().asMap());
        } catch (GifException e) {
            // 业务异常原样抛出（429 限流、503 编码器缺失等），不要把 code 吞成 500
            throw e;
        } catch (IOException e) {
            log.error("GIF 生成失败（IO）: {}", e.getMessage(), e);
            throw new GifException(500, "生成失败：" + e.getMessage() + "（本次未扣费，可稍后重试）");
        } catch (Throwable t) {
            // 兜住所有未预期异常（含 OOM / AWTError / NPE）：原来这些会直接冒到容器变成
            // 没有上下文的 500 白页，日志里也不留痕迹，根本没法排查。
            log.error("GIF 生成异常（未预期）: {}", t.toString(), t);
            throw new GifException(500,
                    "生成失败（内部错误：" + t.getClass().getSimpleName() + "），本次未扣费。"
                            + "请把这条信息反馈给管理员，服务端日志里有完整堆栈。");
        } finally {
            generateSlots.release();
        }
    }

    private record Attempt(GifRenderService.Outcome outcome, List<String> log, List<String> warnings) {
    }

    /**
     * 渲染 + 体积控制 + 可扫性兜底。
     *
     * <p>正常情况只有**一次**整片渲染：参数在 {@code generate} 里已经用单帧探过路，
     * 这里只处理两件必须看真实产物才知道的事 ——
     * 文件体积、以及「单帧能扫 ≠ 成品能扫」的偶发偏差。两者各最多补渲一次，
     * 所以整片渲染上限是 3 次。
     *
     * <p>早先这里是「每次失败都重渲整片」的六轮循环：一份扫不出来的素材要跑 6 × 6s ≈ 37s，
     * 越过 Next dev 代理的 30s 上限，前端拿到的是一句没有上下文的 500 —— 用户以为坏了，
     * 其实文件早就生成好了。调参数本来只需要看一帧，用 {@link #probe} 探路就够。
     */
    private Attempt renderWithFallback(GifOptions opts, BufferedImage bg, BufferedImage qr, Path outFile,
                                       String presetNote) throws IOException {
        GifOptions cur = opts.copy();
        List<String> logLines = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (presetNote != null) {
            logLines.add(presetNote);
        }
        long hardMax = (long) (cur.getTargetSizeMb() * MB);

        GifRenderService.Outcome out = renderService.render(cur, bg, qr, outFile);

        // ① 体积超目标：降一档画布再渲一次。降到 512 还超就认了，硬压会牺牲可扫性
        if (out.bytes() > hardMax && cur.getOutputSize() > MIN_CANVAS) {
            int next = Math.max(MIN_CANVAS, (int) Math.round(cur.getOutputSize() * 0.86));
            logLines.add("体积 " + formatMb(out.bytes()) + "MB 超出目标 " + cur.getTargetSizeMb()
                    + "MB，画布 " + cur.getOutputSize() + " → " + next);
            cur.setOutputSize(next);
            out = renderService.render(cur, bg, qr, outFile);
        }
        if (out.bytes() > hardMax) {
            warnings.add("体积 " + formatMb(out.bytes()) + "MB 超出目标 "
                    + cur.getTargetSizeMb() + "MB（画布已压到 " + cur.getOutputSize()
                    + "，再小就扫不出来了）");
        }

        // ② 可扫性不达标：先用单帧探路定参数，再补渲一次整片
        if (!out.report().allPass()) {
            Suggestion fixed = probe(cur, bg, qr);
            if (fixed != null) {
                cur.setCornerMult(fixed.cornerMult());
                cur.setQrOpacity(fixed.qrOpacity());
                cur.setQrSize(fixed.qrSize());
                logLines.add("可扫性未过，按单帧预判改为：四角 " + round2(fixed.cornerMult())
                        + " / 浓度 " + Math.round(fixed.qrOpacity() * 100)
                        + "% / 边长 " + fixed.qrSize());
                out = renderService.render(cur, bg, qr, outFile);
            }
        }

        return new Attempt(out, logLines, warnings);
    }

    // ------------------------------------------------------------------
    // 订单
    // ------------------------------------------------------------------

    /**
     * 校验订单，返回需要核销的那一笔；免费场景返回 null。
     *
     * <p>与 {@code DynamicQrController} 保持同一套判定：状态、归属、计费项三重比对，
     * 任何一项对不上都不能放行，否则会出现「拿 ¥2 的静态导出订单解锁 GIF」。
     */
    private Order resolveOrder(String orderId, UserContext.CurrentUser user) {
        boolean admin = user != null && "admin".equals(user.getRole());
        boolean paywall = pricingService.isPaywallActive(PricingService.ACTION_GIF, null);

        if (admin || !paywall) {
            // 管理员的订单走 amount=0 免单通道，带了就核销，没带也放行
            return orderId == null || orderId.isBlank() ? null : orderMapper.selectById(orderId);
        }

        if (orderId == null || orderId.isBlank()) {
            throw new GifException(402, "该功能需付费使用，请先完成扫码支付");
        }
        Order order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new GifException(402, "订单不存在，请重新下单");
        }
        if ("used".equals(order.getStatus())) {
            // 已核销但没结果（历史异常单）：允许用建议参数再试一次仍然不行，至少给明确提示
            throw new GifException(402, "该订单已被使用，每次生成都需要单独下单");
        }
        if (!"paid".equals(order.getStatus())) {
            throw new GifException(402, "订单尚未支付或审核未通过，请完成支付或等待审核");
        }
        if (user == null || !Objects.equals(order.getUserId(), user.getUserId())) {
            throw new GifException(402, "该订单不属于当前账号，请重新下单");
        }
        if (!PricingService.ACTION_GIF.equals(order.getActionType())) {
            throw new GifException(402, "订单对应的计费项不匹配，请重新下单");
        }
        return order;
    }

    private void commitOrder(Order order, Path outFile) {
        if (order == null) {
            return;
        }
        order.setStatus("used");
        order.setResultUrl("/uploads/gif/" + outFile.getFileName());
        orderMapper.updateById(order);
    }

    private GenerateResult cachedResult(Order order) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("cached", true);
        // 同订单重放：这份文件当初是核销过的，可扫性按通过处理（前端据此决定标不标红）
        meta.put("scanOk", true);
        return new GenerateResult(order.getResultUrl(), meta,
                Map.of("800", true, "640_blur", true, "480_blur", true));
    }

    private Path outputFile(Order order, GifOptions opts) {
        String base = order != null ? order.getId() : "gif-" + java.util.UUID.randomUUID();
        return Path.of(uploadDirPath, "gif", base + "-" + paramDigest(opts) + ".gif");
    }

    /**
     * 参数指纹，进产物文件名。
     *
     * <p>「可扫性未通过也交付」之后，同一笔订单会被用**不同参数**重复生成。
     * 文件名若只按订单号，第二次必然覆盖第一次，而 `/uploads/**` 带
     * {@code max-age=300} —— 用户改完参数点重试，浏览器给回的仍是上一版，
     * 界面上就是「改了参数什么都没变」。
     *
     * <p>参数相同 → 文件名相同（天然幂等，不产生垃圾）；参数一变 → 新文件，
     * 缓存自然失效。旧文件由 {@code GifCleanupTask} 按 7 天清理。
     */
    private static String paramDigest(GifOptions o) {
        String seed = String.join("|",
                String.valueOf(o.getBackgroundUrl()), String.valueOf(o.getQrUrl()),
                String.valueOf(o.getCaption()), String.valueOf(o.getCountdownTemplate()),
                String.valueOf(o.getWaitSeconds()), String.valueOf(o.getFadeSeconds()),
                String.valueOf(o.getHoldSeconds()), String.valueOf(o.getQrOffsetX()),
                String.valueOf(o.getQrOffsetY()), String.valueOf(o.getQrSize()),
                String.valueOf(o.getQrOpacity()), String.valueOf(o.getCornerMult()),
                String.valueOf(o.getHaloAlpha()), String.valueOf(o.getBlur()),
                String.valueOf(o.getOutputSize()), String.valueOf(o.getTargetSizeMb()));
        return DigestUtils.md5DigestAsHex(seed.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .substring(0, 8);
    }

    // ------------------------------------------------------------------
    // 素材
    // ------------------------------------------------------------------

    /**
     * 解析 /uploads/xxx 到磁盘路径（规则见 {@link UploadPath}）。
     *
     * <p>只接受一级文件名，挡住 {@code ../} 之类的路径穿越 —— 这个参数来自请求体，
     * 不校验的话用户可以读到服务器上任意可读文件。
     */
    private Path resolveUpload(String url, String label) {
        return UploadPath.resolve(uploadDirPath, url, label);
    }

    /**
     * 读素材，解码时按需要降采样。
     *
     * <p>底图最终会被 cover 到画布边长（≤1080），所以源图只要比画布大一点就够；
     * 直接整图解码一张 6000px 的照片会瞬间吃掉 140MB，并发两个就 OOM。
     */
    private BufferedImage readImage(String url, String label, int maxSide) {
        Path path = resolveUpload(url, label);
        try {
            BufferedImage img = ImageOps.readDownscaled(path, maxSide);
            if (img == null) {
                throw new GifException(400, label + "格式不受支持（请用 JPG / PNG）");
            }
            return img;
        } catch (IOException e) {
            throw new GifException(400, label + "读取失败：" + e.getMessage());
        }
    }

    /** 底图：画布的 1.5 倍足够，再多也只是给 cover 增加工作量 */
    private static int backgroundSide(GifOptions opts) {
        return Math.max(1600, opts.getOutputSize() * 3 / 2);
    }

    /** 二维码原图都解不出，说明传错了图，早点拦住别浪费一次完整渲染 */
    private void requireDecodableQr(BufferedImage qr) {
        if (!verifier.decodable(qr)) {
            throw new GifException(400, "二维码图片无法识别，请确认上传的是清晰的二维码图（黑码白底）");
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    static String formatMb(long bytes) {
        return String.format("%.2f", bytes / (double) MB);
    }
}
