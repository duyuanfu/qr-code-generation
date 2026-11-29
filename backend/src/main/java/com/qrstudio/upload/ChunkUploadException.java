package com.qrstudio.upload;

/**
 * 分片上传的业务异常。
 *
 * <p>带 {@code status} 是因为这几种失败对客户端意义完全不同：
 * <ul>
 *   <li>400 —— 参数不合法（序号越界、分片大小不符、文件类型被拒），改请求才有救；</li>
 *   <li>409 —— 分片没传齐，补传缺的那几片即可；</li>
 *   <li>410 —— 上传会话不存在或已过期，只能从头再来。</li>
 * </ul>
 * 客户端据此决定「重试同一片」还是「重新开始整个上传」。
 */
public class ChunkUploadException extends RuntimeException {

    private final int status;

    public ChunkUploadException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }

    public static ChunkUploadException badRequest(String message) {
        return new ChunkUploadException(400, message);
    }

    public static ChunkUploadException conflict(String message) {
        return new ChunkUploadException(409, message);
    }

    public static ChunkUploadException gone(String message) {
        return new ChunkUploadException(410, message);
    }
}
