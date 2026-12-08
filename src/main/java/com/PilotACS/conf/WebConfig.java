/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.347
 *
 */

package com.PilotACS.conf;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.common.security.AuthInterceptor;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.web.server.Compression;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.server.ConfigurableServletWebServerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.util.unit.DataSize;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerTypePredicate;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.PathMatchConfigurer;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Web 配置 */
@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;
    private final CpeProperties cpeProperties;

    @Override
    public void configurePathMatch(PathMatchConfigurer configurer) {
        configurer.addPathPrefix("/api", HandlerTypePredicate.forAnnotation(
                        org.springframework.web.bind.annotation.RestController.class)
                .and(clazz -> !clazz.getPackageName().startsWith("org.springdoc")));
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/doc/index.html").setViewName("redirect:/doc.html");
        registry.addRedirectViewController("/app/login", "/");
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        List<String> excludes = new ArrayList<>(List.of(
                "/api/user/login",
                "/error",
                "/favicon.ico",
                "/v3/api-docs/**",
                "/swagger-ui/**",
                "/doc.html",
                "/doc/index.html",
                "/webjars/**",
                "/knife4j/**"));
        cpeProperties.getPaths().forEach(p -> {
            String path = p.startsWith("/") ? p : "/" + p;
            excludes.add(path);
            excludes.add(path + "/**");
        });
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/**")
                .excludePathPatterns(excludes);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns("*")
                .allowedMethods("*")
                .allowedHeaders("*")
                .maxAge(3600);
    }

    /** 入口 HTML 禁缓存，避免同一端口切换版本或升级 JAR 后浏览器复用旧的 chunk 映射表 */
    @Bean
    public FilterRegistrationBean<OncePerRequestFilter> indexHtmlNoCacheFilter() {
        FilterRegistrationBean<OncePerRequestFilter> reg = new FilterRegistrationBean<>(new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request,
                                            HttpServletResponse response,
                                            FilterChain filterChain) throws ServletException, IOException {
                String uri = request.getRequestURI();
                if ("/".equals(uri) || "/index.html".equals(uri)) {
                    response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
                    response.setHeader("Pragma", "no-cache");
                    response.setDateHeader("Expires", 0);
                }
                filterChain.doFilter(request, response);
            }
        });
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE);
        reg.addUrlPatterns("/", "/index.html");
        return reg;
    }

    /** 代码级默认开启 Gzip 压缩（无需改外置 application.yml，降低静态分片传输体积约 75%） */
    @Bean
    public WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> servletCompressionCustomizer() {
        return factory -> {
            Compression compression = new Compression();
            compression.setEnabled(true);
            compression.setMinResponseSize(DataSize.ofBytes(1024));
            compression.setMimeTypes(new String[]{
                    "text/html", "text/xml", "text/plain", "text/css",
                    "text/javascript", "application/javascript",
                    "application/json", "application/xml", "image/svg+xml"
            });
            factory.setCompression(compression);
        };
    }
}
