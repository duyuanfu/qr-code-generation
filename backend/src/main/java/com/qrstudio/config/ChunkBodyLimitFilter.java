package com.qrstudio.config;

import com.qrstudio.upload.ChunkedUploadService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * 给 {@code PUT /api/upload/chunk} 的请求体加一道体积闸门。
 *
 * <p><b>为什么需要（而不是在 Controller 里判断）：</b>该端点用
 * {@code @RequestBody byte[]} 接收裸字节，Spring 会先把<b>整个请求体</b>读进堆内存，
 * 之后 {@code writeChunk} 里的长度校验才跑得到。也就是说，登录用户随手发一个
 * 500MB 的 body，进程就已经为它分配了 500MB —— 几个并发就能把堆打爆（OOM），
 * 而校验代码根本来不及拒绝。只有在 Filter 里、body 被读取<b>之前</b>拦，才真正有意义。
 *
 * <p>两道判断：
 * <ol>
 *   <li>有 {@code Content-Length}：超过 {@link #MAX_BODY_BYTES} 直接 413，一个字节都不读；</li>
 *   <li>分块传输（无 {@code Content-Length}）：读多少不知道，只能把输入流包一层计数器，
 *       读到超限立即中断，内存占用依然有界（代价是状态码变成 400，因为 IOException
 *       是消息转换器抛出来的）。</li>
 * </ol>
 *
 * <p>上限取 2 × 单片大小（8MB）：正常客户端每一片都恰好等于 {@code chunkSize}（4MB，
 * 末片更小），留一倍余量是为了将来调大分片时不必同步改这里，同时任何超过 8MB 的片
 * 都属于异常请求 —— 继续读下去只会白白消耗内存和带宽。
 *
 * <p>它比鉴权拦截器（{@code AuthInterceptor}）更早执行，所以未登录的大 body 同样在这里被挡掉。
 * 这不影响安全性：拒绝得越早越好。
 */
@Slf4j
@Component
public class ChunkBodyLimitFilter extends OncePerRequestFilter {

    private static final String CHUNK_PATH = "/api/upload/chunk";

    private static final long MAX_BODY_BYTES = ChunkedUploadService.CHUNK_SIZE * 2L;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!"PUT".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        // getRequestURI 含 context-path，部署在子路径下时也能正确匹配
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return !CHUNK_PATH.equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long declared = request.getContentLengthLong();
        if (declared > MAX_BODY_BYTES) {
            log.warn("拒绝超大分片：{} 声明 {} 字节（上限 {}），来源 {}",
                    request.getRequestURI(), declared, MAX_BODY_BYTES, request.getRemoteAddr());
            reject(response);
            return;
        }
        if (declared >= 0) {
            chain.doFilter(request, response);
            return;
        }
        // Transfer-Encoding: chunked —— 没有 Content-Length 可用，只能边读边卡
        chain.doFilter(new CappedRequest(request, MAX_BODY_BYTES), response);
    }

    private static void reject(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType("application/json;charset=UTF-8");
        // 不回读剩余 body：Tomcat 的 maxSwallowSize 也不会去吞这么大的量，连接会被关掉，
        // 对客户端来说就是「这一片被服务端拒绝了」，重试也无济于事（正常客户端不会走到这里）
        response.getWriter().write("{\"success\":false,\"error\":\"分片体积超过上限，请检查客户端分片大小\"}");
        response.flushBuffer();
    }

    /** 把请求体输入流换成带计数上限的版本，供「无 Content-Length」的分块传输使用 */
    private static final class CappedRequest extends HttpServletRequestWrapper {

        private final long limit;

        private ServletInputStream stream;

        private CappedRequest(HttpServletRequest request, long limit) {
            super(request);
            this.limit = limit;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (stream == null) {
                stream = new CappedInputStream(super.getInputStream(), limit);
            }
            return stream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null || encoding.isBlank()
                    ? StandardCharsets.UTF_8
                    : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }

    private static final class CappedInputStream extends ServletInputStream {

        private final ServletInputStream delegate;

        private final long limit;

        private long count;

        private CappedInputStream(ServletInputStream delegate, long limit) {
            this.delegate = delegate;
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b >= 0) {
                count++;
                ensureWithinLimit();
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            long remaining = limit - count;
            if (remaining < 0) {
                throw overLimit();
            }
            // 只多读 1 字节用于判定越界，避免为了「发现超限」再吞进一大块内存
            int cap = (int) Math.min(len, remaining + 1);
            int n = delegate.read(buf, off, cap);
            if (n > 0) {
                count += n;
                ensureWithinLimit();
            }
            return n;
        }

        private void ensureWithinLimit() throws IOException {
            if (count > limit) {
                throw overLimit();
            }
        }

        private IOException overLimit() {
            log.warn("分片请求体超过上限 {} 字节，已中断读取", limit);
            return new IOException("分片请求体超过上限 " + limit + " 字节");
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            delegate.setReadListener(listener);
        }
    }
}
