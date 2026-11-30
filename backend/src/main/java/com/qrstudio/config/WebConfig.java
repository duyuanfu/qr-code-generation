package com.qrstudio.config;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.File;
import java.time.Duration;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;

    private final UploadRateLimitInterceptor uploadRateLimitInterceptor;

    @Value("${app.upload.dir:data/uploads}")
    private String uploadDir;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/uploads/**");

        // 限流必须排在鉴权之后：用户维度的 key 来自 AuthInterceptor 写入的 UserContext。
        // 分片上传只限「开会话」（/api/upload/chunk/init）这一步：一次会话的体量已经由
        // 声明的 fileSize 卡死在 500MB 以内，限住 init 就等于限住了总量；
        // 而每一片都过桶的话，30 次/分钟根本传不完一个 500MB 的文件（要 63 片）。
        registry.addInterceptor(uploadRateLimitInterceptor)
                .addPathPatterns("/api/upload", "/api/upload/chunk/init")
                .excludePathPatterns("/api/uploads/**");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns("*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        File dir = new File(uploadDir);
        String absolutePath = dir.getAbsolutePath().replace("\\", "/");
        if (!absolutePath.endsWith("/")) {
            absolutePath += "/";
        }

        // 上传目录的文件名就是内容哈希（SHA-256），本来可以放心长缓存。
        // 唯一的例外是 VideoCompat：HEVC→H.264 转码是**原地覆盖同一个文件名**
        // （URL 被写进数据库和已印刷的二维码里，改不了），所以缓存必须能在几分钟内
        // 自然过期，否则手机 / Cloudflare 会继续拿旧的 HEVC 字节，表现为「转码完了还是黑屏」。
        // 之前这里不设头，Cloudflare 按默认给 max-age=14400（4 小时），正是踩了这个坑。
        registry.addResourceHandler("/uploads/**")
                .addResourceLocations("file:" + absolutePath)
                .setCacheControl(CacheControl.maxAge(Duration.ofMinutes(5))
                        .cachePublic()
                        .staleWhileRevalidate(Duration.ofMinutes(10)));
    }
}
