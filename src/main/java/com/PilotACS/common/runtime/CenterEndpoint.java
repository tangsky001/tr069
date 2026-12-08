package com.PilotACS.common.runtime;

import org.springframework.stereotype.Component;
import java.net.URI;

/** 统计上报共用的编译期内置中心地址，禁止外置配置或环境变量重定向。 */
@Component
public class CenterEndpoint {
    private final String base;

    public CenterEndpoint() {
        base = RuntimeBytes.center().replaceAll("/+$", "");
        URI uri = URI.create(base);
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (uri.getPath() != null && !uri.getPath().isEmpty())) {
            throw new IllegalStateException("内置中心地址必须是 HTTP(S) 主机与端口");
        }
    }

    public URI uri(String endpoint) { return URI.create(base + endpoint); }
}
