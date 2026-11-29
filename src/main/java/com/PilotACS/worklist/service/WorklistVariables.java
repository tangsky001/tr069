package com.PilotACS.worklist.service;

import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.template.model.TemplateFieldDefs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 工单变量定义 */
public final class WorklistVariables {

    /** 房间号没登记时的兜底值 */
    public static final String DEFAULT_ROOM = "0000";

    /** 未识别的 %xxx% 占位符（长度 2~25，防止误伤正常文本） */
    private static final Pattern UNRESOLVED_PLACEHOLDER = Pattern.compile("%[A-Za-z_][A-Za-z0-9_]{1,23}%");

    private WorklistVariables() {
    }

    /** 变量清单 */
    public static List<Map<String, Object>> forCategory(String category) {
        String cat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> def : TemplateFieldDefs.FIELD_DEFS) {
            if (!cat.equalsIgnoreCase(String.valueOf(def.get("category")))) {
                continue;
            }
            boolean secret = "password".equals(String.valueOf(def.get("inputType")));
            Object dv = def.get("defaultValue");
            Map<String, Object> var = new LinkedHashMap<>();
            var.put("name", String.valueOf(def.get("key")));
            var.put("label", String.valueOf(def.get("label")));
            var.put("secret", secret);
            var.put("example", dv == null ? "" : String.valueOf(dv));
            out.add(var);
        }
        return out;
    }

    /** 未填变量补模板默认值，空值键移除 */
    public static Map<String, String> applyDefaults(String category, Map<String, String> values) {
        Map<String, String> filled = values == null ? new LinkedHashMap<>() : new LinkedHashMap<>(values);
        String cat = category == null ? "" : category.trim();
        for (Map<String, Object> def : TemplateFieldDefs.FIELD_DEFS) {
            if (!String.valueOf(def.get("category")).equalsIgnoreCase(cat)) {
                continue;
            }
            String key = String.valueOf(def.get("key"));
            String cur = filled.get(key);
            if (cur != null && cur.isBlank()) {
                filled.remove(key);
            }
        }
        return filled;
    }

    /** 占位替换：%room% → 房间号，%desc% → 光猫备注 */
    public static String resolve(String template, String room, String desc) {
        return resolve(template, room, desc, false);
    }

    /** 按字段键判断是否敏感字段后替换（敏感字段跳过未识别占位符校验） */
    public static String resolveField(String fieldKey, String template, String room, String desc) {
        return resolve(template, room, desc, isSecretFieldKey(fieldKey));
    }

    /**
     * 占位替换主逻辑：
     * %room% 缺房间号、%desc% 缺备注时直接报错（原先静默替换成 0000/空串，
     * 导致 WiFi 名称/备注下发成错误值且无提示）；非敏感字段存在未识别
     * 占位符也直接报错，避免把 "%xxx%" 原样发给设备。
     */
    public static String resolve(String template, String room, String desc, boolean secretField) {
        if (template == null || template.indexOf('%') < 0) {
            return template;
        }
        String out = template;
        if (out.contains("%room%")) {
            if (room == null || room.isBlank()) {
                throw new BusinessException("参数包含 %room% 占位符，但设备未配置房间号，请先填写房间号后重试");
            }
            out = out.replace("%room%", room.trim());
        }
        if (out.contains("%desc%")) {
            if (desc == null || desc.isBlank()) {
                throw new BusinessException("参数包含 %desc% 占位符，但设备未配置备注，请先填写备注后重试");
            }
            out = out.replace("%desc%", desc.trim());
        }
        if (!secretField) {
            Matcher m = UNRESOLVED_PLACEHOLDER.matcher(out);
            if (m.find()) {
                throw new BusinessException("参数包含未识别的占位符: " + m.group());
            }
        }
        return out;
    }

    /** 敏感字段（密码/密钥类）判定：模板默认值里常见未识别占位符，跳过校验 */
    private static boolean isSecretFieldKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String lower = key.trim().toLowerCase(Locale.ROOT);
        return lower.contains("password") || lower.contains("wpa_key") || lower.contains("passphrase")
                || lower.contains("secret") || lower.contains("presharedkey")
                || lower.contains("key_value") || lower.contains("sip_user_info");
    }
}
