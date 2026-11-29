/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.771
 *
 */

package com.PilotACS.service;

import com.PilotACS.common.enums.ClientType;
import com.PilotACS.entity.SysLoginLog;
import com.PilotACS.mapper.SysLoginLogMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 登录日志服务 */
@Service
public class SysLoginLogService extends ServiceImpl<SysLoginLogMapper, SysLoginLog> {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** 解析时间参数，兼容 yyyy-MM-dd HH:mm:ss 与 yyyy-MM-dd'T'HH:mm:ss 两种格式 */
    private static LocalDateTime parseDateTime(String s) {
        String v = s.trim();
        if (v.contains("T")) {
            return LocalDateTime.parse(v, INPUT);
        }
        return LocalDateTime.parse(v, FMT);
    }

    /** 按条件查询登录日志 */
    public List<Map<String, Object>> search(Long limit, String ip, String source, String from, String to) {
        LambdaQueryWrapper<SysLoginLog> qw = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(ip)) {
            qw.like(SysLoginLog::getIp, ip);
        }
        if (StringUtils.hasText(source)) {
            qw.eq(SysLoginLog::getSource, source.toUpperCase());
        }
        try {
            if (StringUtils.hasText(from)) {
                qw.ge(SysLoginLog::getCreatedAt, parseDateTime(from));
            }
            if (StringUtils.hasText(to)) {
                qw.le(SysLoginLog::getCreatedAt, parseDateTime(to));
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("时间格式应为 yyyy-MM-dd HH:mm:ss 或 yyyy-MM-ddTHH:mm:ss");
        }
        qw.orderByDesc(SysLoginLog::getId);
        long size = (limit == null || limit <= 0) ? 200 : Math.min(limit, 1000);
        List<Map<String, Object>> list = new ArrayList<>();
        for (SysLoginLog log : this.page(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, size), qw).getRecords()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("username", log.getUsername());
            row.put("ip", log.getIp());
            row.put("source", log.getSource());
            row.put("sourceText", ClientType.of(log.getSource()).getLabel());
            boolean success = log.getSuccess() != null && log.getSuccess() == 1;
            row.put("success", success);
            row.put("resultText", success ? "成功" : "失败");
            row.put("userAgent", log.getUserAgent());
            row.put("createdAtText", log.getCreatedAt() == null ? "-" : FMT.format(log.getCreatedAt()));
            list.add(row);
        }
        return list;
    }
}
