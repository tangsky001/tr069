/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.960
 *
 */

package com.PilotACS.acl;

import com.PilotACS.common.result.Result;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.UserContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.Set;

/** 设备级 ACL 拦截器：在 API 层统一拦截 /olt/{id}** 端点。 */
@Component
@RequiredArgsConstructor
public class OltAclInterceptor implements HandlerInterceptor {

    /** 拦截器直接放行的端点前缀 */
    private static final Set<String> OPEN_SEGMENTS = Set.of(
            "list", "save", "delete", "options", "test", "web-accounts");

    private final DeviceAclService aclService;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!(handler instanceof HandlerMethod)) {
            return true;
        }
        LoginUser user = UserContext.get();
        if (user == null) {
            reject(response, "未登录");
            return false;
        }
        String uri = request.getRequestURI();
        int idx = uri.indexOf("/olt/");
        if (idx < 0) {
            return true;
        }
        String sub = uri.substring(idx + 5);
        String method = request.getMethod();
        // 非超管的写操作必须具备对应模块权限（olt:delete / olt:update / olt:view）
        if (!(user.isSuperAdmin() || "GET".equalsIgnoreCase(method))) {
            String requiredPerm = resolveOltWritePerm(method, sub);
            if (requiredPerm != null && !hasPerm(user, requiredPerm)) {
                reject(response, "无 OLT " + ("olt:delete".equals(requiredPerm) ? "删除" : "操作") + "权限");
                return false;
            }
        }
        if (aclService.isAdmin(user)) {
            return true;
        }
        if (sub.isBlank()) {
            return true;
        }
        Long oltId = extractOltId(request, sub);
        if (oltId == null) {
            String first = cleanSegment(sub.split("/")[0]);
            if (OPEN_SEGMENTS.contains(first) || first.startsWith("session-pool")) {
                return true;
            }
            reject(response, "非法的 OLT 设备路径");
            return false;
        }
        String action = "GET".equalsIgnoreCase(method) ? "view" : "operate";
        if (!aclService.allowed(user, oltId, action)) {
            reject(response, "无该设备的" + ("view".equals(action) ? "查看" : "操作") + "权限");
            return false;
        }
        return true;
    }

    /** 非超管写操作所需模块权限；返回 null 表示该操作不额外要求模块权限 */
    private String resolveOltWritePerm(String method, String sub) {
        String norm = sub == null ? "" : sub.toLowerCase();
        if ("DELETE".equalsIgnoreCase(method) || norm.equals("delete") || norm.startsWith("delete/")
                || norm.contains("/ont/delete")) {
            return "olt:delete";
        }
        // 这些写方法本质是只读探测/同步动作，放宽到 olt:view
        if (norm.equals("test") || norm.endsWith("/test") || norm.endsWith("/ont-query")
                || norm.endsWith("/port-optics") || norm.startsWith("session-pool/keepalive")
                || norm.endsWith("/preview") || norm.endsWith("/previews") || norm.endsWith("/sync")
                || norm.endsWith("/quick-sync") || norm.endsWith("/sync-section") || norm.endsWith("/refresh")
                || norm.endsWith("/ont-reg/scan")) {
            return "olt:view";
        }
        return "olt:update";
    }

    private boolean hasPerm(LoginUser user, String perm) {
        return user.getPermissions() != null && user.getPermissions().contains(perm);
    }

    /** 优先取路径变量里的 id，其次按首段解析；无法解析返回 null */
    private Long extractOltId(HttpServletRequest request, String sub) {
        Object attr = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (attr instanceof Map<?, ?> vars) {
            Object idVal = vars.get("id");
            if (idVal == null) {
                idVal = vars.get("oltId");
            }
            if (idVal != null) {
                try {
                    return Long.parseLong(String.valueOf(idVal).trim());
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        String first = cleanSegment(sub.split("/")[0]);
        if (OPEN_SEGMENTS.contains(first) || first.startsWith("session-pool")) {
            return null;
        }
        try {
            return Long.parseLong(first);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 去掉分号后的矩阵参数（如 /olt/1;jsessionid=xx） */
    private String cleanSegment(String seg) {
        if (seg == null) {
            return "";
        }
        int semi = seg.indexOf(';');
        return semi >= 0 ? seg.substring(0, semi) : seg;
    }

    private void reject(HttpServletResponse response, String msg) throws Exception {
        response.setStatus(200);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(Result.fail(Result.FORBIDDEN, msg)));
    }
}
