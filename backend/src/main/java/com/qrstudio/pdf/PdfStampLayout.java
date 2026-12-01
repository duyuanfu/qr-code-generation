package com.qrstudio.pdf;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;

/**
 * PDF 盖章版式：把「扫码查看」的二维码画到页面的哪个位置、多大、盖几页。
 *
 * <p><b>为什么存在 style_config 里而不是新开一列</b>：盖不盖章、盖在哪，
 * 本质是这条活码的展示配置，和二维码样式同一个生命周期、同一个读写入口。
 * 塞进同一个 JSON 可以少一列、少一次迁移（虽然 {@code SchemaMigrator} 能加列），
 * 老前端读不懂这个键也只会忽略。以后要做「后台改位置」时再抽成列也不迟。
 *
 * <p><b>坐标语义</b>：这里说的 mm 都是「<b>视觉坐标</b>」—— 也就是用户看到的那一页，
 * 原点在左上角，x 向右、y 向下（和设计工具一致）。PDF 内部是左下原点、y 向上，
 * 且页面可能带 90/270 度旋转，换算统一在 {@link PdfStampService} 里做。
 *
 * <p>预设位固定用 10mm 内边距，不开放配置：二维码必须离开裁切线，
 * 留一个能被手指捏住的边距，比多一个滑杆有用。
 * 注意这个 10mm（以及下面的 {@code widthMm}）都按「A4 上的 mm」理解：
 * 页面比 A4 大多少倍，{@link PdfStampService} 就等比放大多少倍，
 * 否则一页把像素当 pt 存的扫描件（短边 800mm）上，10mm 边距等于贴边。
 */
public record PdfStampLayout(
        Preset preset,
        double offsetXMm,
        double offsetYMm,
        double widthMm,
        boolean allPages) {

    /** 8 个预设位 + 自定义；顺序与前端面板一致 */
    public enum Preset {
        TOP_LEFT, TOP_CENTER, TOP_RIGHT,
        MIDDLE_LEFT, MIDDLE_RIGHT,
        BOTTOM_LEFT, BOTTOM_CENTER, BOTTOM_RIGHT,
        CUSTOM;

        static Preset of(String raw) {
            if (raw == null) {
                return TOP_RIGHT;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                // 老数据 / 手改 JSON 里的未知值：退回右上角，绝不因为版式字段写错就整页不盖章
                return TOP_RIGHT;
            }
        }
    }

    /** 25mm ≈ 一枚硬币，A4 上不抢版面，手机 20cm 外能扫 */
    public static final double DEFAULT_WIDTH_MM = 25;
    /** 预设位到页面边缘的距离（A4 基准，大页面会由服务端等比放大） */
    public static final double PRESET_MARGIN_MM = 10;
    /**
     * 最小 18mm：二维码是 37 模块（29 + 4 边静区 ×2），18mm 下每模块约 0.49mm，
     * 已经贴着印刷可扫的下限；再小就需要 600dpi 以上的印刷精度和很近的扫码距离。
     */
    private static final double MIN_WIDTH_MM = 18;
    private static final double MAX_WIDTH_MM = 80;
    private static final double MAX_OFFSET_MM = 2000;

    /**
     * 从 style_config 解析。没有 {@code pdfStamp} 键、或 {@code enabled} 不为 true，
     * 一律返回 null（= 不盖章）。默认关是产品要求：用户勾了才有。
     */
    public static PdfStampLayout from(JsonNode styleConfig) {
        if (styleConfig == null || !styleConfig.isObject()) {
            return null;
        }
        JsonNode node = styleConfig.path("pdfStamp");
        if (!node.isObject() || !node.path("enabled").asBoolean(false)) {
            return null;
        }
        return new PdfStampLayout(
                Preset.of(node.path("preset").asText(null)),
                clamp(node.path("offsetXMm").asDouble(PRESET_MARGIN_MM), 0, MAX_OFFSET_MM),
                clamp(node.path("offsetYMm").asDouble(PRESET_MARGIN_MM), 0, MAX_OFFSET_MM),
                clamp(node.path("widthMm").asDouble(DEFAULT_WIDTH_MM), MIN_WIDTH_MM, MAX_WIDTH_MM),
                "all".equalsIgnoreCase(node.path("pages").asText("first")));
    }

    /**
     * 缓存版本号的种子。
     *
     * <p>盖章产物是「原文件 + 版式 + 二维码内容」的纯函数，所以这个种子一变，
     * 产物就该重新生成；URL 里的 {@code ?v=} 直接用它，改位置后旧缓存自动失效。
     */
    public String versionSeed() {
        return String.format(Locale.ROOT, "%s|%.1f|%.1f|%.1f|%s",
                preset, offsetXMm, offsetYMm, widthMm, allPages ? "all" : "first");
    }

    private static double clamp(double value, double min, double max) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }
}
