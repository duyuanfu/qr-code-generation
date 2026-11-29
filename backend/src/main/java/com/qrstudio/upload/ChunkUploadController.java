package com.qrstudio.upload;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分片上传接口。
 *
 * <p>四个动作：{@code init} 开会话 → {@code PUT} 逐片传 → {@code complete} 合并 → {@code abort} 放弃。
 *
 * <p>响应体刻意与一次性上传 {@code POST /api/upload} 保持同构：成功都是
 * {@code {success:true, ...}}，失败都是 {@code {success:false, error:"..."}}，
 * 这样前端只需要一套解析逻辑（413 / 429 / 401 那些 HTTP 状态码分支也能复用）。
 *
 * <p>鉴权靠 {@code AuthInterceptor} 的 {@code /api/upload} 前缀匹配，四个接口都在保护范围内。
 * 限流只挂在 {@code init} 上：一次会话最多 500MB，卡住「开会话」就等于卡住了总量；
 * 若把限流挂到每一片上，30 次/分钟的桶会让 500MB 的文件（63 片）根本传不完。
 */
@RestController
@RequestMapping("/api/upload/chunk")
@RequiredArgsConstructor
public class ChunkUploadController {

    private final ChunkedUploadService chunkedUploadService;

    public record InitRequest(String fileName, long fileSize, String contentType) {
    }

    public record CompleteRequest(String uploadId) {
    }

    /** 开会话：校验文件名 / 大小 / 格式，返回分片方案 */
    @PostMapping("/init")
    public ResponseEntity<Map<String, Object>> init(@RequestBody InitRequest request) {
        try {
            ChunkedUploadService.InitResult result =
                    chunkedUploadService.init(request.fileName(), request.fileSize(), request.contentType());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("uploadId", result.uploadId());
            body.put("chunkSize", result.chunkSize());
            body.put("totalChunks", result.totalChunks());
            return ResponseEntity.ok(body);
        } catch (ChunkUploadException e) {
            return fail(e);
        }
    }

    /**
     * 上传一片。请求体就是裸字节（{@code application/octet-stream}），
     * 不走 multipart —— 少一层 boundary 解析、少一次临时文件落盘，8MB 的片直接进内存。
     */
    @PutMapping
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("uploadId") String uploadId,
            @RequestParam("index") int index,
            @RequestBody(required = false) byte[] data) {
        try {
            long received = chunkedUploadService.writeChunk(uploadId, index, data);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("index", index);
            body.put("received", received);
            return ResponseEntity.ok(body);
        } catch (ChunkUploadException e) {
            return fail(e);
        }
    }

    /** 合并：返回结构与一次性上传一致，前端可以直接并入 mediaList */
    @PostMapping("/complete")
    public ResponseEntity<Map<String, Object>> complete(@RequestBody CompleteRequest request) {
        try {
            ChunkedUploadService.StoredFile file = chunkedUploadService.complete(request.uploadId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", file.id());
            item.put("name", file.name());
            item.put("url", file.url());
            item.put("size", file.size());
            item.put("type", file.type());

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("files", List.of(item));
            return ResponseEntity.ok(body);
        } catch (ChunkUploadException e) {
            return fail(e);
        }
    }

    /** 放弃：客户端取消 / 切走页面时调用，立刻回收磁盘 */
    @DeleteMapping
    public ResponseEntity<Map<String, Object>> abort(@RequestParam("uploadId") String uploadId) {
        chunkedUploadService.abort(uploadId);
        return ResponseEntity.ok(Map.of("success", true));
    }

    private static ResponseEntity<Map<String, Object>> fail(ChunkUploadException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("error", e.getMessage());
        return ResponseEntity.status(HttpStatus.valueOf(e.getStatus())).body(body);
    }
}
