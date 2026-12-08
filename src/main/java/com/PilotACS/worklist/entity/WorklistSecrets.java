package com.PilotACS.worklist.entity;

import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 工单参数与步骤出参共用的密码遮罩；不修改执行对象。 */
public final class WorklistSecrets {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SECRET_KEYS = Set.of(
            "password", "wpa_key", "super_password", "telnet_password", "sip_user_info");

    private WorklistSecrets() {
    }

    public static String maskParameters(String parameters) {
        if (parameters == null || parameters.isBlank()) {
            return parameters;
        }
        try {
            return JSON.writeValueAsString(mask(JSON.readValue(parameters, Object.class)));
        } catch (JsonProcessingException e) {
            Logs.warn(Logs.Module.SYSTEM, "工单参数非合法 JSON，已降级整体遮罩", "错误", e.getOriginalMessage());
            return "******";
        }
    }

    public static Object mask(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> copy = new LinkedHashMap<>();
            source.forEach((key, item) -> {
                String name = String.valueOf(key);
                copy.put(name, SECRET_KEYS.contains(name.toLowerCase(Locale.ROOT))
                        && item != null && !String.valueOf(item).isBlank() ? "******" : mask(item));
            });
            return copy;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(WorklistSecrets::mask).toList();
        }
        return value;
    }
}
