package com.qrstudio.pdf;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.qrstudio.entity.DynamicQr;
import com.qrstudio.mapper.DynamicQrMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;

/**
 * 落地页取 PDF 的唯一入口：{@code GET /api/qr/{shortCode}/doc.pdf?v=xxx}
 *
 * <p>有这个端点，是因为「预览」和「下载/打印」必须是同一份字节 ——
 * 用户屏幕上看到的右上角有码，打出来才有码；否则就是两套产物、
 * 两套缓存、两套 bug。盖章在 {@link PdfStampService} 里按需生成并缓存，
 * 这里只负责把文件发出去。
 *
 * <p><b>为什么自己写 Range</b>：pdf.js 是分页拉的，服务端不回 {@code 206}
 * 它就只能整包下载完再出第一页 —— 几十 MB 的标书在手机上就是白屏十几秒。
 * Spring 对 {@code @ResponseBody Resource} 不会自动处理 Range
 * （需要 Handler 或 {@code ResourceRegion}），与其绕，不如这里 40 行说清楚。
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PdfStampController {

    private static final int BUFFER_SIZE = 64 * 1024;

    private final DynamicQrMapper dynamicQrMapper;
    private final PdfStampService pdfStampService;

    @GetMapping("/api/qr/{shortCode}/doc.pdf")
    public void doc(@PathVariable("shortCode") String shortCode,
                    @RequestParam(name = "download", required = false) String download,
                    HttpServletRequest request,
                    HttpServletResponse response) throws IOException {
        DynamicQr qr = dynamicQrMapper.selectOne(
                new LambdaQueryWrapper<DynamicQr>().eq(DynamicQr::getShortCode, shortCode));
        if (qr == null || qr.getDeletedAt() != null) {
            // 与 /api/qr/dynamic/{shortCode} 保持同一句 404：不透露「曾经存在过」
            writeNotFound(response);
            return;
        }

        PdfStampService.Prepared prepared = pdfStampService.prepare(qr);
        if (prepared == null) {
            writeNotFound(response);
            return;
        }

        // 盖章版是 (原件 + 版式 + shortCode) 的纯函数，URL 里的 v 已经代表了这三者，
        // 可以放心长缓存；原件仍按 /uploads 的口径给 5 分钟 —— 它可能被原地转码覆盖。
        if (prepared.stamped()) {
            response.setHeader("Cache-Control", "public, max-age=86400, immutable");
        } else {
            response.setHeader("Cache-Control", "public, max-age=300, stale-while-revalidate=600");
        }
        // 排查线上到底走没走盖章：curl -I 一行就能看出来，不用翻日志
        response.setHeader("X-Pdf-Stamp", prepared.stamped() ? "on" : "off");
        response.setHeader("ETag", "\"" + prepared.etag() + "\"");

        String ifNoneMatch = request.getHeader("If-None-Match");
        if (ifNoneMatch != null && ifNoneMatch.contains(prepared.etag())) {
            response.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }

        /*
         * 下载：走同一个 URL 加 ?download=1，而不是另开一个端点。
         *
         * 理由和「预览与打印同一份字节」一样 —— 下载出去的文件必须带码，
         * 而且必须和用户屏幕上看到的是同一份缓存产物（同一个 v）。
         * 单独开 /download 端点只会多出一条能绕开盖章的路。
         */
        if (isDownload(download)) {
            response.setHeader("Content-Disposition", attachment(prepared.downloadName()));
        }

        send(prepared.file(), request, response);
    }

    private boolean isDownload(String value) {
        return value != null && (value.isEmpty() || "1".equals(value)
                || "true".equalsIgnoreCase(value) || "yes".equalsIgnoreCase(value));
    }

    /**
     * 中文文件名必须同时给两个 filename：老客户端读 {@code filename}，
     * 支持 RFC 5987 的读 {@code filename*}。只给前者会变成一串问号。
     */
    private String attachment(String name) {
        String ascii = name.replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "_");
        String encoded = java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    private void send(File file, HttpServletRequest request, HttpServletResponse response) throws IOException {
        long total = file.length();
        response.setContentType(MediaType.APPLICATION_PDF_VALUE);
        response.setHeader("Accept-Ranges", "bytes");

        long start = 0;
        long end = total - 1;
        boolean partial = false;

        String range = request.getHeader("Range");
        if (range != null && range.startsWith("bytes=")) {
            long[] resolved = parseRange(range, total);
            if (resolved == null) {
                response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                response.setHeader("Content-Range", "bytes */" + total);
                return;
            }
            start = resolved[0];
            end = resolved[1];
            partial = true;
        }

        long length = end - start + 1;
        response.setStatus(partial ? HttpServletResponse.SC_PARTIAL_CONTENT : HttpServletResponse.SC_OK);
        if (partial) {
            response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + total);
        }
        response.setContentLengthLong(length);

        if ("HEAD".equalsIgnoreCase(request.getMethod()) || length <= 0) {
            return;
        }

        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            OutputStream out = response.getOutputStream();
            byte[] buffer = new byte[BUFFER_SIZE];
            long remaining = length;
            while (remaining > 0) {
                int read = raf.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    break;
                }
                out.write(buffer, 0, read);
                remaining -= read;
            }
            out.flush();
        } catch (IOException e) {
            // 手机端拖动进度条时会大量取消请求，连接被重置是常态，不该刷 error 日志
            log.debug("PDF 发送中断（{}）：{}", file.getName(), e.getMessage());
        }
    }

    /**
     * 解析单段 Range。多段请求（{@code bytes=0-1,5-6}）极少见且 pdf.js 不用，
     * 按「不合法」处理让客户端退回整包下载，比实现 multipart/byteranges 划算。
     *
     * @return {start, end}；不合法返回 null
     */
    private long[] parseRange(String header, long total) {
        String spec = header.substring("bytes=".length()).split(",")[0].trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        try {
            String from = spec.substring(0, dash).trim();
            String to = spec.substring(dash + 1).trim();
            long start;
            long end;
            if (from.isEmpty()) {
                // bytes=-500：最后 500 字节
                long suffix = Long.parseLong(to);
                if (suffix <= 0) {
                    return null;
                }
                start = Math.max(0, total - suffix);
                end = total - 1;
            } else {
                start = Long.parseLong(from);
                end = to.isEmpty() ? total - 1 : Long.parseLong(to);
            }
            if (start < 0 || start >= total || end < start) {
                return null;
            }
            return new long[]{start, Math.min(end, total - 1)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void writeNotFound(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"success\":false,\"code\":404,\"message\":\"未找到该二维码内容\"}");
    }
}
