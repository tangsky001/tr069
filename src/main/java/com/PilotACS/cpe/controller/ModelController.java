/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.controller;

import com.PilotACS.acl.DeviceAclService;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.service.ModelProfileService;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.result.Result;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 机型模板库接口（前端 /models/**） */
@RestController
@RequestMapping("/models")
@RequiredArgsConstructor
public class ModelController {

    /** 批量查询设备数上限 */
    private static final int MAX_BATCH_SNS = 200;

    private final ModelProfileService modelProfileService;
    private final DeviceAclService aclService;

    @GetMapping("/adapt-status")
    public Result<Map<String, Object>> adaptStatus(@RequestParam(required = false) String sns) {
        if (sns == null || sns.isBlank()) {
            return Result.ok(Map.of());
        }
        // 去掉没有查看权限的 SN，避免越权探测台账存在性
        LoginUser user = UserContext.get();
        List<String> allowed = new ArrayList<>();
        for (String raw : sns.split(",")) {
            String sn = raw.trim();
            if (sn.isEmpty()) {
                continue;
            }
            if (allowed.size() >= MAX_BATCH_SNS) {
                throw new BusinessException(400, "单次查询设备数不能超过 " + MAX_BATCH_SNS);
            }
            if (!aclService.allowedOnu(user, sn, "view")) {
                continue;
            }
            allowed.add(sn);
        }
        return Result.ok(modelProfileService.adaptStatus(allowed));
    }

    /** 能力申报候选值 */
    @GetMapping("/capability-options")
    public Result<Map<String, Object>> capabilityOptions() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> isps = new ArrayList<>();
        for (IspVariant v : IspVariant.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("v", v.code());
            item.put("t", v.label());
            isps.add(item);
        }
        out.put("isp", isps);
        out.put("ports", List.of("1", "2", "4", "8"));
        out.put("sips", List.of("无", "1", "2", "4", "8"));
        out.put("speeds", List.of("自动", "10/100", "10/100/1000", "10/100/1000/2500"));
        out.put("wifiSpecs", List.of("无", "2.4G", "2.4G+5G"));
        return Result.ok(out);
    }
}
