package com.PilotACS.cpe.util;

import com.PilotACS.common.exception.BusinessException;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 批量 SN 入参解析与上限校验 */
public final class BatchSnUtils {

    public static final int MAX_BATCH_SNS = 200;

    private BatchSnUtils() {
    }

    public static List<String> batchSns(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof String text) {
            return normalizeBatchSns(Arrays.asList(text.split(",")), MAX_BATCH_SNS);
        }
        if (raw instanceof Collection<?> values) {
            return normalizeBatchSns(values, MAX_BATCH_SNS);
        }
        throw new BusinessException(400, "sns 必须是 SN 列表或逗号分隔的字符串");
    }

    public static List<String> normalizeBatchSns(Collection<?> raw, int maxLimit) {
        Set<String> sns = new LinkedHashSet<>();
        if (raw != null) {
            for (Object value : raw) {
                if (value == null) {
                    continue;
                }
                if (!(value instanceof String sn)) {
                    throw new BusinessException(400, "SN 必须是字符串");
                }
                if (!sn.isBlank()) {
                    sns.add(sn.trim());
                    if (sns.size() > maxLimit) {
                        throw new BusinessException(400, "单次批量操作最多支持 " + maxLimit + " 台设备");
                    }
                }
            }
        }
        return List.copyOf(sns);
    }
}
