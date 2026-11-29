/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.536
 *
 */

package com.PilotACS.common.utils;

import jakarta.servlet.http.HttpServletRequest;

/** 客户端 IP 提取 */
public final class IpUtil {

    private IpUtil() {
    }

    public static String getClientIp(HttpServletRequest request) {
        // 仅当直连方是本机回环（即前面确实挂了本机反向代理）时才信任转发头，防止伪造 X-Forwarded-For
        String remote = request.getRemoteAddr();
        if (!isTrustedProxy(remote)) {
            return remote;
        }
        String[] headers = {"X-Forwarded-For", "X-Real-IP", "Proxy-Client-IP", "WL-Proxy-Client-IP"};
        for (String h : headers) {
            String ip = request.getHeader(h);
            if (ip != null && !ip.isBlank() && !"unknown".equalsIgnoreCase(ip)) {
                return ip.split(",")[0].trim();
            }
        }
        return remote;
    }

    /** 是否为本机回环地址（可信反向代理） */
    private static boolean isTrustedProxy(String addr) {
        return "127.0.0.1".equals(addr) || "::1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr);
    }
}
