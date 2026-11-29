/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.controller;

import com.PilotACS.acl.DeviceAclService;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.result.Result;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.RequiresPermission;
import com.PilotACS.common.security.UserContext;
import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.BrandName;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.service.BusinessPaths;
import com.PilotACS.cpe.service.BusinessSnapshotService;
import com.PilotACS.cpe.service.CapabilityDetector;
import com.PilotACS.cpe.service.DeviceAdminService;
import com.PilotACS.cpe.service.DeviceSipService;
import com.PilotACS.cpe.service.DispatchService;
import com.PilotACS.cpe.service.ModelProfileService;
import com.PilotACS.cpe.service.TaskService;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.result.Result;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** 设备管理接口（前端 web/src/api/device.js） */
@RestController
@RequestMapping("/device")
@RequiredArgsConstructor
public class DeviceController {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 排序键白名单 */
    private static final Map<String, String> SORT_COLUMNS = Map.of(
            "manufacturer", "manufacturer",
            "productClass", "product_class",
            "hardwareVersion", "hardware_version",
            "softwareVersion", "software_version",
            "createdAt", "created_at",
            "lastContactTime", "last_inform_ms");
    /** 分页大小上限 */
    private static final int MAX_PAGE_SIZE = 200;
    /** 导出条数上限 */
    private static final int MAX_EXPORT_ROWS = 5000;
    /** 批量业务查询设备数上限 */
    private static final int MAX_BATCH_SNS = 100;
    /** 批量任务查询设备数上限 */
    private static final int MAX_ACTIVE_SNS = 200;
    /** Ping 诊断目标：IP/域名合法字符 */
    private static final Pattern HOST_PATTERN = Pattern.compile("^[A-Za-z0-9._:\\-]{1,255}$");
    /** 通用 RPC 白名单（Custom 单独走管理员校验） */
    private static final Set<String> ALLOWED_RPCS = Set.of("Reboot", "FactoryReset",
            "GetParameterValues", "GetParameterNames", "SetParameterValues", "AddObject",
            "DeleteObject", "Download", "GetRPCMethods", "RefreshBusiness", "AdaptProbe");
    /** Download fileType 白名单 */
    private static final Set<String> ALLOWED_DOWNLOAD_FILE_TYPES = Set.of(
            "1 Firmware Upgrade Image", "2 Web Content", "3 Vendor Configuration File");
    private static final DateTimeFormatter EXPORT_TIME_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private final CpeStore store;
    private final CpeProperties props;
    private final CwmpService cwmpService;
    private final TaskService taskService;
    private final DispatchService dispatchService;
    private final BusinessSnapshotService snapshotService;
    private final ModelProfileService modelProfileService;
    private final com.PilotACS.cpe.service.CapabilityDetector capabilityDetector;
    private final DeviceAclService aclService;
    private final DeviceAdminService deviceAdminService;
    private final com.PilotACS.cpe.service.DeviceSipService deviceSipService;
    private final com.PilotACS.service.SysOperLogService operLogService;

    private static final Map<String, String> ACTION_TEXT = Map.of(
            "view", "查看", "operate", "操作", "update", "编辑", "delete", "删除");

    /** 单设备动作权限校验 */
    private void requireOnu(String sn, String action) {
        if (!aclService.allowedOnu(UserContext.get(), sn, action)) {
            throw new BusinessException(403, "无该光猫的" + ACTION_TEXT.getOrDefault(action, action) + "权限");
        }
    }

    /** 是否可看设备敏感值（超管，或有全局编辑权且对该设备有操作权） */
    private boolean canViewDeviceSecrets(String sn) {
        LoginUser u = UserContext.get();
        if (u == null) {
            return false;
        }
        if (u.isSuperAdmin()) {
            return true;
        }
        boolean hasGlobal = u.getPermissions() != null && u.getPermissions().contains("device:update");
        return hasGlobal && sn != null && !sn.isBlank() && aclService.allowedOnu(u, sn, "operate");
    }

    /** 列表查询公共过滤条件（含数据权限隐藏 SN 过滤） */
    private void buildFilterWhere(StringBuilder where, List<Object> args,
                                  String sn, String isp, String deviceType, String roomNo) {
        if (sn != null && !sn.isBlank()) {
            where.append(" AND sn LIKE ?");
            args.add("%" + sn.trim() + "%");
        }
        if (isp != null && !isp.isBlank()) {
            where.append(" AND isp = ?");
            args.add(isp);
        }
        if (deviceType != null && !deviceType.isBlank()) {
            where.append(" AND device_type = ?");
            args.add(deviceType);
        }
        if (roomNo != null && !roomNo.isBlank()) {
            where.append(" AND room_no LIKE ?");
            args.add("%" + roomNo.trim() + "%");
        }
        Set<String> hidden = aclService.hiddenOnuRefs(UserContext.get());
        if (hidden != null && !hidden.isEmpty()) {
            where.append(" AND sn NOT IN (");
            for (int i = 0; i < hidden.size(); i++) {
                where.append(i == 0 ? "?" : ",?");
            }
            where.append(")");
            args.addAll(hidden);
        }
    }

    @GetMapping("/page")
    public Result<Map<String, Object>> page(@RequestParam(defaultValue = "1") int page,
                                            @RequestParam(defaultValue = "20") int size,
                                            @RequestParam(required = false) String sn,
                                            @RequestParam(required = false) String isp,
                                            @RequestParam(required = false) String deviceType,
                                            @RequestParam(required = false) String roomNo,
                                            @RequestParam(required = false) String sortKey,
                                            @RequestParam(required = false) String sortOrder,
                                            @RequestParam(required = false) String optic) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        buildFilterWhere(where, args, sn, isp, deviceType, roomNo);
        // 收光筛选：ok=有有效收光数据，none=没有
        if (optic != null && !optic.isBlank()) {
            String opt = optic.trim().toLowerCase(Locale.ROOT);
            if ("ok".equals(opt) || "none".equals(opt)) {
                Set<String> withOptic = store.findSnsWithOpticalData();
                if ("ok".equals(opt)) {
                    if (withOptic.isEmpty()) {
                        return Result.ok(Map.of("items", List.of(), "total", 0));
                    }
                    where.append(" AND sn IN (");
                } else if (!withOptic.isEmpty()) {
                    where.append(" AND sn NOT IN (");
                }
                if (!withOptic.isEmpty()) {
                    int idx = 0;
                    for (String s : withOptic) {
                        where.append(idx++ == 0 ? "?" : ",?");
                        args.add(s);
                    }
                    where.append(")");
                }
            }
        }
        String orderBy = "last_inform_ms DESC";
        if (sortKey != null && SORT_COLUMNS.containsKey(sortKey)) {
            orderBy = SORT_COLUMNS.get(sortKey) + ("desc".equalsIgnoreCase(sortOrder) ? " DESC" : " ASC");
        }
        int total = store.countDevices(where.toString(), args.toArray());
        List<Map<String, Object>> rows = store.pageDevices(where.toString(), args.toArray(),
                orderBy, (safePage - 1) * safeSize, safeSize);

        // 本页设备业务参数批量取，避免逐设备查库
        List<String> pageSns = rows.stream().map(r -> str(r.get("sn")))
                .filter(s -> s != null && !s.isBlank()).toList();
        Map<String, Map<String, String>> bizBatch = store.loadBizParamsBatch(pageSns);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = camel(row);
            String rowSn = str(row.get("sn"));
            item.put("online", "online".equals(row.get("status")));
            item.put("ispText", IspVariant.text(str(row.get("isp"))));
            Map<String, String> bizParams = bizBatch.getOrDefault(rowSn, Map.of());
            Map<String, Object> biz = new LinkedHashMap<>();
            String oui = str(row.get("oui"));
            biz.put("title", (oui == null || oui.isBlank() ? "" : oui + "-") + rowSn);
            biz.put("mac", pickDeviceMac(bizParams));
            biz.put("ponType", bizParams.entrySet().stream()
                    .filter(e -> e.getKey().contains("PON") && e.getKey().endsWith(".Mode"))
                    .map(Map.Entry::getValue).findFirst().orElse("GE"));
            Map.Entry<String, String> rxEntry = BusinessSnapshotService.pickRxPowerEntry(bizParams);
            biz.put("opticText", rxEntry == null ? null
                    : BusinessSnapshotService.formatRxPowerText(rxEntry.getKey(), rxEntry.getValue()));
            biz.put("uptimeText", uptimeText(bizParams.entrySet().stream()
                    .filter(e -> e.getKey().endsWith(".UpTime"))
                    .map(Map.Entry::getValue).findFirst().orElse(null)));
            biz.put("ip", bizParams.entrySet().stream()
                    .filter(e -> e.getKey().endsWith("ExternalIPAddress"))
                    .map(Map.Entry::getValue).findFirst().orElse(null));
            item.put("biz", biz);
            items.add(item);
        }
        return Result.ok(Map.of("items", items, "total", total));
    }

    /** CSV 导出（防注入：=+-@\t\r 开头的单元格前置单引号） */
    @RequiresPermission("device:update")
    @GetMapping("/export")
    public Result<Map<String, Object>> export(@RequestParam(required = false) String sns,
                                              @RequestParam(required = false) String sn,
                                              @RequestParam(required = false) String isp,
                                              @RequestParam(required = false) String deviceType,
                                              @RequestParam(required = false) String roomNo) {
        List<Map<String, Object>> rows;
        if (sns != null && !sns.isBlank()) {
            LoginUser user = UserContext.get();
            List<String> allowed = new ArrayList<>();
            for (String raw : sns.split(",")) {
                String s = raw.trim();
                if (s.isEmpty() || !aclService.allowedOnu(user, s, "view")) {
                    continue;
                }
                allowed.add(s);
                if (allowed.size() >= MAX_EXPORT_ROWS) {
                    break;
                }
            }
            Map<String, Map<String, Object>> map = store.findDevicesBatch(allowed);
            rows = new ArrayList<>();
            for (String s : allowed) {
                Map<String, Object> r = map.get(s);
                if (r != null) {
                    rows.add(r);
                }
            }
        } else {
            StringBuilder where = new StringBuilder(" WHERE 1=1");
            List<Object> args = new ArrayList<>();
            buildFilterWhere(where, args, sn, isp, deviceType, roomNo);
            rows = store.pageDevices(where.toString(), args.toArray(),
                    "last_inform_ms DESC", 0, MAX_EXPORT_ROWS);
        }
        StringBuilder csv = new StringBuilder();
        csv.append("SN,OUI,厂商,型号,硬件版本,软件版本,运营商,状态,房间号,备注,最后上报时间\r\n");
        for (Map<String, Object> map : rows) {
            String mfr = str(map.get("manufacturer"));
            String mfrLabel = mfr == null ? ""
                    : (BrandName.label(mfr) != null ? BrandName.label(mfr) : BrandName.text(mfr));
            csv.append(csvCell(str(map.get("sn")))).append(',')
                    .append(csvCell(str(map.get("oui")))).append(',')
                    .append(csvCell(mfrLabel)).append(',')
                    .append(csvCell(str(map.get("product_class")))).append(',')
                    .append(csvCell(str(map.get("hardware_version")))).append(',')
                    .append(csvCell(str(map.get("software_version")))).append(',')
                    .append(csvCell(IspVariant.text(str(map.get("isp"))))).append(',')
                    .append(csvCell("online".equals(map.get("status")) ? "在线" : "离线")).append(',')
                    .append(csvCell(str(map.get("room_no")))).append(',')
                    .append(csvCell(str(map.get("remark")))).append(',')
                    .append(csvCell(fmtMs(map.get("last_inform_ms")))).append("\r\n");
        }
        String fileName = "devices_" + EXPORT_TIME_FMT.format(LocalDateTime.now()) + ".csv";
        operLogService.log("设备", "导出设备台账", "条数=" + rows.size());
        return Result.ok(Map.of("fileName", fileName, "content", csv.toString(), "count", rows.size()));
    }

    /** CSV 单元格转义 + 公式注入防护 */
    private static String csvCell(String raw) {
        if (raw == null) {
            return "";
        }
        String v = raw;
        if (!v.isEmpty()) {
            char c = v.charAt(0);
            if (c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r') {
                v = "'" + v;
            }
        }
        if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }

    /** 台账页 MAC 展示：优先设备信息 MAC，其次 WAN 口，排除 Hosts/关联设备的邻居 MAC */
    private static String pickDeviceMac(Map<String, String> bizParams) {
        String wan = null;
        String other = null;
        for (Map.Entry<String, String> e : bizParams.entrySet()) {
            String k = e.getKey();
            if (!k.endsWith("MACAddress") || k.contains(".Hosts.Host.") || k.contains(".AssociatedDevice.")) {
                continue;
            }
            if (k.contains("DeviceInfo.")) {
                return e.getValue();
            }
            if (wan == null && k.contains("WANDevice.")) {
                wan = e.getValue();
                continue;
            }
            if (other == null) {
                other = e.getValue();
            }
        }
        return wan != null ? wan : other;
    }

    @GetMapping("/stat")
    public Result<Map<String, Integer>> stat() {
        return Result.ok(store.deviceStat(aclService.hiddenOnuRefs(UserContext.get())));
    }

    @GetMapping("/online")
    public Result<List<Map<String, Object>>> online() {
        Set<String> hidden = aclService.hiddenOnuRefs(UserContext.get());
        List<Map<String, Object>> visible = new ArrayList<>();
        List<String> sns = new ArrayList<>();
        for (Map<String, Object> row : store.onlineDevices()) {
            String sn = str(row.get("sn"));
            if (hidden != null && hidden.contains(sn)) {
                continue;
            }
            visible.add(row);
            sns.add(sn);
        }
        // 批量取排队任务数，避免在线设备逐个查库
        Map<String, Integer> pendingMap = store.countQueuedBySn(sns);
        List<Map<String, Object>> out = new ArrayList<>(visible.size());
        for (Map<String, Object> row : visible) {
            String sn = str(row.get("sn"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sn", sn);
            item.put("oui", row.get("oui"));
            item.put("state", "online");
            item.put("softwareVersion", row.get("software_version"));
            item.put("pendingCount", pendingMap.getOrDefault(sn, 0));
            item.put("lastContactTime", fmtMs(row.get("last_inform_ms")));
            out.add(item);
        }
        return Result.ok(out);
    }

    @GetMapping("/{sn}")
    public Result<Map<String, Object>> detail(@PathVariable String sn) {
        requireOnu(sn, "view");
        Map<String, Object> row;
        try {
            row = store.findDevice(sn);
        } catch (Exception e) {
            throw new BusinessException(404, "设备不存在");
        }
        Map<String, Object> device = camel(row);
        device.put("connectionRequestUrl", row.get("connection_request_url"));
        device.put("cwmpVersion", row.get("cwmp_version"));
        device.put("lastContactTime", fmtMs(row.get("last_inform_ms")));
        device.put("ispText", IspVariant.text(str(row.get("isp"))));
        return Result.ok(Map.of("device", device, "session", sessionInfo(sn, row)));
    }

    @GetMapping("/{sn}/status")
    public Result<Map<String, Object>> status(@PathVariable String sn) {
        requireOnu(sn, "view");
        Map<String, Object> row;
        try {
            row = store.findDevice(sn);
        } catch (Exception e) {
            throw new BusinessException(404, "设备不存在");
        }
        return Result.ok(sessionInfo(sn, row));
    }

    @RequiresPermission("device:update")
    @PostMapping("/{sn}/remark")
    public Result<Void> remark(@PathVariable String sn, @RequestBody Map<String, Object> body) {
        requireOnu(sn, "update");
        if (!store.deviceExists(sn)) {
            throw new BusinessException(404, "设备不存在");
        }
        Map<String, Object> cols = new LinkedHashMap<>();
        cols.put("room_no", strOrEmpty(body.get("roomNo")));
        cols.put("remark", strOrEmpty(body.get("remark")));
        Object isp = body.get("isp");
        if (isp != null && !String.valueOf(isp).isBlank()) {
            cols.put("isp", IspVariant.canonical(String.valueOf(isp)));
        }
        store.updateDeviceColumns(sn, cols);
        return Result.ok();
    }

    @GetMapping("/poll-config")
    public Result<Map<String, Object>> pollConfig() {
        return Result.ok(Map.of(
                "listSeconds", props.getListPollSeconds(),
                "taskSeconds", props.getTaskPollSeconds(),
                "bizSeconds", props.getBizPollSeconds(),
                "rpcSeconds", props.getRpcPollSeconds(),
                "rpcMaxAttempts", props.getRpcMaxAttempts(),
                "detailRpcSeconds", props.getDetailRpcPollSeconds(),
                "detailRpcMaxAttempts", props.getDetailRpcMaxAttempts()));
    }

    @GetMapping("/rpc/methods")
    public Result<List<String>> rpcMethods() {
        return Result.ok(List.of("Reboot", "FactoryReset", "GetParameterValues", "GetParameterNames",
                "SetParameterValues", "AddObject", "DeleteObject", "Download", "GetRPCMethods"));
    }

    @GetMapping("/rpc/quick-commands")
    public Result<Map<String, String>> quickCommands() {
        Map<String, String> cmds = new LinkedHashMap<>();
        cmds.put("reboot", "Reboot");
        cmds.put("batch-reboot", "Reboot");
        cmds.put("factory-reset", "FactoryReset");
        cmds.put("factoryReset", "FactoryReset");
        cmds.put("factory-clear", "FactoryReset");
        cmds.put("deep-factory-reset", "FactoryReset");
        cmds.put("deep-factory-clear", "FactoryReset");
        cmds.put("refresh-biz", "RefreshBusiness");
        cmds.put("probe-tree", "AdaptProbe");
        cmds.put("list-methods", "GetRPCMethods");
        cmds.put("probe", "GetRPCMethods");
        return Result.ok(cmds);
    }

    @GetMapping("/rpc/progress-labels")
    public Result<Map<String, Object>> progressLabels() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String rpc : List.of("Reboot", "FactoryReset", "SetParameterValues", "Download",
                "RefreshBusiness", "AdaptProbe", "GetParameterValues", "GetParameterNames",
                "AddObject", "DeleteObject", "GetRPCMethods", "Custom")) {
            out.put(rpc, Map.of("running", "正在下发 " + rpc, "success", rpc + " 已完成", "fail", rpc + " 失败"));
        }
        out.put("default", Map.of("running", "正在下发", "success", "已完成", "fail", "下发失败"));
        return Result.ok(out);
    }

    @GetMapping("/tasks/active")
    public Result<Map<String, Object>> activeTasks(@RequestParam(required = false) String sns) {
        // 去重 + 限量 + 逐个权限校验
        List<String> list = new ArrayList<>();
        if (sns != null && !sns.isBlank()) {
            LinkedHashSet<String> dedup = new LinkedHashSet<>();
            for (String raw : sns.split(",")) {
                String s = raw.trim();
                if (s.isEmpty() || !dedup.add(s)) {
                    continue;
                }
                if (dedup.size() > MAX_ACTIVE_SNS) {
                    throw new BusinessException(400, "单次查询设备数不能超过 " + MAX_ACTIVE_SNS);
                }
                requireOnu(s, "view");
                list.add(s);
            }
        }
        Map<String, List<Map<String, Object>>> grouped = store.activeTasksBySn(list);
        Map<String, Object> out = new LinkedHashMap<>();
        for (String sn : list) {
            List<Map<String, Object>> rawTasks = grouped.getOrDefault(sn, List.of());
            List<Map<String, Object>> tasks = new ArrayList<>(rawTasks.size());
            for (Map<String, Object> t : rawTasks) {
                String type = str(t.get("type"));
                String status = str(t.get("status"));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", t.get("id"));
                item.put("taskNo", t.get("task_no"));
                item.put("label", labelOf(type));
                item.put("phase", status);
                item.put("phaseKey", status);
                item.put("queuedText", "queued".equals(status) ? "排队中" : "执行中");
                tasks.add(item);
            }
            Map<String, Object> snInfo = new LinkedHashMap<>();
            snInfo.put("tasks", tasks);
            // 本次查询返回的任务数即待执行数（与 tasks 一致，避免再逐 sn 查库）
            snInfo.put("rpcPending", rawTasks.size());
            out.put(sn, snInfo);
        }
        return Result.ok(out);
    }

    @RequiresPermission("device:update")
    @PostMapping("/dispatch")
    public Result<Map<String, Object>> dispatch(@RequestBody Map<String, Object> body) {
        Object snsObj = body.get("sns");
        List<String> sns = new ArrayList<>();
        if (snsObj instanceof List<?> list) {
            for (Object o : list) {
                if (o != null && !String.valueOf(o).isBlank()) {
                    sns.add(String.valueOf(o).trim());
                }
            }
        } else if (snsObj instanceof String s && !s.isBlank()) {
            for (String sn : s.split(",")) {
                if (!sn.isBlank()) {
                    sns.add(sn.trim());
                }
            }
        }
        for (String sn : sns) {
            requireOnu(sn, "operate");
        }
        Map<String, Object> out = dispatchService.dispatch(body);
        operLogService.log("设备", "直发下发（不走工单）",
                "设备=" + sns + "，受理成功=" + out.get("submitted") + "，失败=" + out.get("failed"));
        return Result.ok(out);
    }

    @RequiresPermission("device:update")
    @PostMapping("/{sn}/rpc/{rpcName}")
    public Result<Map<String, Object>> dispatchRpc(@PathVariable String sn,
                                                   @PathVariable String rpcName,
                                                   @RequestBody(required = false) Map<String, Object> args) {
        requireOnu(sn, "operate");
        if (rpcName == null || rpcName.isBlank()) {
            throw new BusinessException(400, "缺少 RPC 方法名");
        }
        // Custom 透传仅管理员；其余走白名单
        if ("Custom".equals(rpcName)) {
            if (!aclService.isAdmin(UserContext.get())) {
                throw new BusinessException(403, "仅管理员允许下发 Custom RPC");
            }
        } else if (!ALLOWED_RPCS.contains(rpcName)) {
            throw new BusinessException(400, "不支持的 RPC 方法: " + rpcName);
        }
        Map<String, Object> params = args == null ? Map.of() : args;
        if ("Download".equals(rpcName)) {
            String url = str(params.get("url"));
            if (url == null || !url.startsWith("http://") && !url.startsWith("https://")) {
                throw new BusinessException(400, "Download url 必须以 http:// 或 https:// 开头");
            }
            String fileType = str(params.get("fileType"));
            if (fileType != null && !fileType.isBlank() && !ALLOWED_DOWNLOAD_FILE_TYPES.contains(fileType)) {
                throw new BusinessException(400, "不支持的 Download fileType: " + fileType);
            }
        }
        String operator = UserContext.get() == null ? "console" : UserContext.get().getUsername();
        long taskId = taskService.createTask(sn, rpcName, params, operator);
        String action = switch (rpcName) {
            case "Reboot" -> "重启设备";
            case "FactoryReset" -> "恢复出厂设置";
            default -> "下发RPC " + rpcName;
        };
        operLogService.log("设备", action, "sn=" + sn + "，任务=" + taskId);
        return Result.ok(Map.of("queued", true, "taskId", taskId));
    }

    /** IPPing 诊断：写诊断参数触发设备测 ping，返回任务号 */
    @PostMapping("/{sn}/diagnostics/ping")
    public Result<Map<String, Object>> pingDiagnostics(@PathVariable String sn,
                                                       @RequestBody Map<String, Object> body) {
        requireOnu(sn, "operate");
        String host = body == null || body.get("host") == null
                ? "" : String.valueOf(body.get("host")).trim();
        if (host.isEmpty() || !HOST_PATTERN.matcher(host).matches()) {
            throw new BusinessException(400, "目标地址不合法，请输入有效的 IP 或域名");
        }
        Map<String, Object> device;
        try {
            device = store.findDevice(sn);
        } catch (Exception e) {
            throw new BusinessException(404, "设备不存在");
        }
        String root = str(device.get("root_node"));
        if (root == null || root.isBlank()) {
            DeviceData dd = new DeviceData();
            dd.loadAll(store.loadParams(sn));
            root = BusinessPaths.detectRoot(dd, props.getDefaultRootNode());
        }
        String prefix = root.startsWith("Device.")
                ? "Device.IP.Diagnostics.IPPing."
                : "InternetGatewayDevice.IPPingDiagnostics.";
        List<Map<String, String>> values = List.of(
                Map.of("name", prefix + "Host", "value", host, "type", "string"),
                Map.of("name", prefix + "NumberOfRepetitions", "value", "4", "type", "unsignedInt"),
                Map.of("name", prefix + "DiagnosticsState", "value", "Requested", "type", "string"));
        String operator = UserContext.get() == null ? "console" : UserContext.get().getUsername();
        long taskId = taskService.createTask(sn, "SetParameterValues",
                Map.of("values", values, "readback", false), operator);
        operLogService.log("设备", "IPPing 诊断", "sn=" + sn + "，target=" + host + "，taskId=" + taskId);
        return Result.ok(Map.of("taskId", taskId, "target", host, "path", prefix));
    }

    @RequiresPermission("device:update")
    @GetMapping("/{sn}/admin-account")
    public Result<Map<String, Object>> adminAccount(@PathVariable String sn) {
        requireOnu(sn, "operate");
        Map<String, Object> out = deviceAdminService.queryAdminAccount(sn);
        operLogService.log("设备", "查询超管密码",
                "sn=" + sn + "，结果=" + out.get("status") + "，账号数="
                        + (out.get("accounts") == null ? 0 : ((java.util.List<?>) out.get("accounts")).size()));
        return Result.ok(out);
    }

    @RequiresPermission("device:update")
    @GetMapping("/{sn}/telnet")
    public Result<Map<String, Object>> telnetStatus(@PathVariable String sn) {
        requireOnu(sn, "view");
        return Result.ok(deviceAdminService.telnetStatus(sn));
    }

    @RequiresPermission("device:update")
    @PostMapping("/{sn}/telnet")
    public Result<Map<String, Object>> telnetSwitch(@PathVariable String sn,
                                                    @RequestBody Map<String, Object> body) {
        requireOnu(sn, "operate");
        boolean enabled = Boolean.parseBoolean(str(body.get("enabled")));
        Boolean wanAccess = body.get("wanAccess") == null ? null
                : Boolean.parseBoolean(str(body.get("wanAccess")));
        Map<String, Object> out = deviceAdminService.setTelnet(sn, enabled, wanAccess);
        String status = str(out.get("status"));
        operLogService.log("设备", enabled ? "开启 Telnet" : "关闭 Telnet",
                "sn=" + sn + "，结果=" + status
                        + (wanAccess == null ? "" : "，WAN侧访问=" + wanAccess));
        // 失败/不支持直接回错误码，让前端弹出失败原因而不是误显示成功
        if ("fail".equals(status) || "unsupported".equals(status)) {
            String msg = str(out.get("message"));
            return Result.fail(400, msg == null || msg.isBlank() ? "Telnet 设置失败" : msg);
        }
        return Result.ok(out);
    }

    @RequiresPermission("device:update")
    @GetMapping("/{sn}/telnet/credentials")
    public Result<Map<String, Object>> telnetCredentials(@PathVariable String sn) {
        requireOnu(sn, "operate");
        Map<String, Object> out = deviceAdminService.telnetCredentials(sn);
        operLogService.log("设备", "查询 Telnet 凭据",
                "sn=" + sn + "，结果=" + out.get("status")
                        + (out.get("enableTaskId") != null ? "（已自动下发开启，任务=" + out.get("enableTaskId") + "）" : ""));
        return Result.ok(out);
    }

    /** 语音线路清单（SIP URI 脱敏；无查看密钥权限的把密码打码） */
    @GetMapping("/{sn}/sip/lines")
    public Result<List<Map<String, Object>>> sipLines(@PathVariable String sn) {
        requireOnu(sn, "view");
        List<Map<String, Object>> lines = deviceSipService.lines(sn);
        if (lines != null) {
            sanitizeSipUrisRecursive(lines);
            if (!canViewDeviceSecrets(sn)) {
                for (Map<String, Object> line : lines) {
                    Object pwd = line.get("password");
                    if (pwd != null && !String.valueOf(pwd).isBlank()) {
                        line.put("password", "******");
                    }
                }
            }
        }
        return Result.ok(lines);
    }

    /** 按路下发 SIP 配置 */
    @RequiresPermission("device:update")
    @PostMapping("/{sn}/sip")
    public Result<Map<String, Object>> sipSubmit(@PathVariable String sn,
                                                 @RequestBody Map<String, Object> body) {
        requireOnu(sn, "operate");
        Map<String, Object> out = deviceSipService.submit(sn, body);
        operLogService.log("设备", "SIP 语音直发下发",
                "sn=" + sn + "，线路=" + out.get("lines")
                        + "，受理成功=" + out.get("submitted") + "，失败=" + out.get("failed"));
        return Result.ok(out);
    }

    /** 手动设置参数（只走 SetParameterValues） */
    @RequiresPermission("device:update")
    @PostMapping("/{sn}/params/set")
    public Result<Void> setParams(@PathVariable String sn, @RequestBody Map<String, Object> body) {
        requireOnu(sn, "operate");
        Object items = body.get("items");
        if (!(items instanceof List<?> list) || list.isEmpty()) {
            throw new BusinessException(400, "items 不能为空");
        }
        List<Map<String, Object>> values = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            String name = str(m.get("name"));
            if (name == null || name.isBlank()) {
                throw new BusinessException(400, "items 存在缺少 name 的条目");
            }
            Map<String, Object> nv = new LinkedHashMap<>();
            nv.put("name", name);
            nv.put("value", m.get("value") == null ? "" : str(m.get("value")));
            nv.put("type", m.get("type") == null ? "string" : str(m.get("type")));
            values.add(nv);
        }
        if (values.isEmpty()) {
            throw new BusinessException(400, "items 无有效条目");
        }
        String operator = UserContext.get() == null ? "console" : UserContext.get().getUsername();
        taskService.createTask(sn, "SetParameterValues", Map.of("values", values), operator);
        operLogService.log("设备", "手动设置参数", "sn=" + sn + "，参数数=" + values.size());
        return Result.ok();
    }

    /** 快照脱敏：SIP URI 清洗 + 无密钥查看权限时递归打码密码类叶子 */
    private void maskSnapshotSecretsIfReadOnly(String sn, Map<String, Object> snap) {
        if (snap == null) {
            return;
        }
        sanitizeSipUrisRecursive(snap);
        if (canViewDeviceSecrets(sn)) {
            return;
        }
        maskSecretsRecursive(snap);
    }

    /** 递归清洗所有字符串值里的 SIP URI（密码段打码） */
    @SuppressWarnings("unchecked")
    private static void sanitizeSipUrisRecursive(Object node) {
        if (node instanceof Map<?, ?> rawMap) {
            Map<Object, Object> map = (Map<Object, Object>) rawMap;
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                Object val = entry.getValue();
                if (val instanceof Map || val instanceof List) {
                    sanitizeSipUrisRecursive(val);
                    continue;
                }
                if (val instanceof String s && !s.isEmpty()) {
                    String sanitized = BusinessSnapshotService.sanitizeSipUri(s);
                    if (!sanitized.equals(s)) {
                        entry.setValue(sanitized);
                    }
                }
            }
        } else if (node instanceof List<?> list) {
            for (Object item : list) {
                sanitizeSipUrisRecursive(item);
            }
        }
    }

    /** 递归打码密码类叶子（keyValue 及 CpeStore.isSecretLeaf 命中的键） */
    @SuppressWarnings("unchecked")
    private static void maskSecretsRecursive(Object node) {
        if (node instanceof Map<?, ?> rawMap) {
            Map<Object, Object> map = (Map<Object, Object>) rawMap;
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                Object keyObj = entry.getKey();
                String key = keyObj == null ? "" : String.valueOf(keyObj);
                Object val = entry.getValue();
                if (val instanceof Map || val instanceof List) {
                    maskSecretsRecursive(val);
                    continue;
                }
                if (val != null && !String.valueOf(val).isBlank()
                        && ("keyValue".equals(key) || CpeStore.isSecretLeaf(key))) {
                    entry.setValue("******");
                }
            }
        } else if (node instanceof List<?> list) {
            for (Object item : list) {
                maskSecretsRecursive(item);
            }
        }
    }

    @GetMapping("/{sn}/business")
    public Result<Map<String, Object>> business(@PathVariable String sn) {
        requireOnu(sn, "view");
        Map<String, Object> device;
        try {
            device = store.findDevice(sn);
        } catch (Exception e) {
            throw new BusinessException(404, "设备不存在");
        }
        Map<String, Object> snap = snapshotService.readSnapshot(store.findSnapshot(sn));
        if (snap == null) {
            Map<String, CpeParam> params = store.loadParams(sn);
            String status = params.isEmpty() ? "empty" : "success";
            snap = snapshotService.snapshot(device, params, status,
                    "empty".equals(status) ? "设备还没有采集过参数" : null);
        }
        snapshotService.refreshTimes(snap, device);
        maskSnapshotSecretsIfReadOnly(sn, snap);
        return Result.ok(snap);
    }

    @GetMapping("/business/batch")
    public Result<Map<String, Object>> businessBatch(@RequestParam String sns) {
        // 去重 + 限量
        List<String> requested = new ArrayList<>();
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (String raw : sns.split(",")) {
            String s = raw.trim();
            if (s.isEmpty() || !dedup.add(s)) {
                continue;
            }
            if (requested.size() >= MAX_BATCH_SNS) {
                throw new BusinessException(400, "批量查询设备数不能超过 " + MAX_BATCH_SNS);
            }
            requested.add(s);
        }
        LoginUser user = UserContext.get();
        List<String> allowed = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        for (String sn : requested) {
            if (!aclService.allowedOnu(user, sn, "view")) {
                out.put(sn, snapshotService.snapshot(Map.of("sn", sn), Map.of(), "empty",
                        "无该光猫的查看权限"));
                continue;
            }
            allowed.add(sn);
        }
        Map<String, Map<String, Object>> devMap = store.findDevicesBatch(allowed);
        Map<String, String> snapMap = store.findSnapshotsBatch(allowed);
        for (String sn : allowed) {
            Map<String, Object> device = devMap.get(sn);
            if (device == null) {
                out.put(sn, snapshotService.snapshot(Map.of("sn", sn), Map.of(), "empty",
                        "设备不存在或未上报"));
                continue;
            }
            Map<String, Object> snap = snapshotService.readSnapshot(snapMap.get(sn));
            if (snap == null) {
                Map<String, CpeParam> params = store.loadParams(sn);
                snap = snapshotService.snapshot(device, params,
                        params.isEmpty() ? "empty" : "success", null);
            }
            snapshotService.refreshTimes(snap, device);
            maskSnapshotSecretsIfReadOnly(sn, snap);
            out.put(sn, snap);
        }
        return Result.ok(out);
    }

    @PostMapping("/{sn}/business/collect")
    public Result<Map<String, Object>> collect(@PathVariable String sn) {
        requireOnu(sn, "view");
        Map<String, Object> device;
        try {
            device = store.findDevice(sn);
        } catch (Exception e) {
            throw new BusinessException(404, "设备不存在");
        }
        // 离线且无反向连接地址：直接回缓存快照，不白等
        CwmpSession active = cwmpService.findSessionBySn(sn);
        String crUrl = str(device.get("connection_request_url"));
        if ((active == null || active.isEnded()) && (crUrl == null || crUrl.isBlank())) {
            Map<String, CpeParam> params = store.loadParams(sn);
            Map<String, Object> snap = snapshotService.snapshot(device, params, "timeout",
                    "设备当前离线且无反向连接地址，已展示最近一次缓存快照");
            maskSnapshotSecretsIfReadOnly(sn, snap);
            return Result.ok(snap);
        }
        List<String> leaves = modelProfileService.bizRefreshNames(sn);
        long taskId = leaves.isEmpty()
                ? taskService.createTask(sn, "RefreshBusiness",
                        Map.of("__summary", "采集设备业务参数"), "console")
                : taskService.createTask(sn, "GetParameterValues",
                        Map.of("names", leaves, "__summary", "采集设备业务参数（" + leaves.size() + "项）"), "console");
        Map<String, Object> task = taskService.awaitTask(taskId, props.getCollectTimeoutSeconds());
        String taskStatus = task == null ? null : str(task.get("status"));
        // 还在排队（没轮到执行）：撤销排队任务，立即返回，不占用接口线程
        if ("queued".equals(taskStatus)) {
            taskService.cancelQueuedTask(taskId, sn, "采集等待超时取消排队");
        }
        Map<String, Object> result = task == null ? Map.of() : taskService.resultOf(task);
        String status;
        String message = null;
        if ("fail".equals(taskStatus)) {
            status = "fail";
            message = str(task.get("fault_string"));
            if (message == null || message.isBlank()) {
                message = "设备采集返回错误";
            }
        } else if ("success".equals(taskStatus)) {
            status = str(result.getOrDefault("collectStatus", "success"));
            if ("empty".equals(status)) {
                message = "设备未返回有效业务参数";
            }
        } else {
            status = "timeout";
            message = "采集超时，设备没有在等待时间内回参";
        }
        Map<String, CpeParam> params = store.loadParams(sn);
        Map<String, Object> snap = snapshotService.snapshot(device, params, status, message);
        if ("success".equals(status)) {
            try {
                store.saveSnapshot(sn, snapshotService.toJson(snap));
            } catch (Exception e) {
                Logs.warn(Logs.Module.CPE, "保存业务快照失败", "sn", sn, "原因", e.getMessage());
            }
        }
        maskSnapshotSecretsIfReadOnly(sn, snap);
        return Result.ok(snap);
    }

    /** 会话里是否有活跃的 AdaptProbe（当前 RPC 或排队中） */
    private static boolean hasActiveSessionProbe(CwmpSession session) {
        if (session == null || session.isEnded()) {
            return false;
        }
        if (session.getCurrent() != null && !session.getCurrent().isCompleted()
                && "AdaptProbe".equals(session.getCurrent().getType())) {
            return true;
        }
        return session.getQueue().stream().anyMatch(r -> "AdaptProbe".equals(r.getType()));
    }

    /** 只保留真实观测过（ts>0）的参数，剔除模板预置的占位值 */
    private static Map<String, CpeParam> observedOnly(Map<String, CpeParam> all) {
        Map<String, CpeParam> obs = new LinkedHashMap<>();
        if (all != null) {
            for (Map.Entry<String, CpeParam> e : all.entrySet()) {
                if (e.getValue() == null || e.getValue().ts() == 0) {
                    continue;
                }
                obs.put(e.getKey(), e.getValue());
            }
        }
        return obs;
    }

    @RequiresPermission("model:update")
    @PostMapping("/{sn}/adaptation/test")
    public Result<Map<String, Object>> adaptTest(@PathVariable String sn,
                                                 @RequestBody Map<String, Object> declared) {
        requireOnu(sn, "operate");
        Map<String, Object> device;
        try {
            device = store.findDevice(sn);
        } catch (Exception e) {
            throw new BusinessException(404, "设备不存在");
        }
        // 锁内取存量参数 + 会话数据合并，避免与 Inform 写入交错
        ReentrantLock lock = cwmpService.lockFor(sn);
        lock.lock();
        Map<String, CpeParam> stored;
        boolean probeInFlight;
        try {
            stored = new LinkedHashMap<>(store.loadParams(sn));
            CwmpSession activeSession = cwmpService.findSessionBySn(sn);
            probeInFlight = hasActiveSessionProbe(activeSession)
                    || store.countActiveTasks(sn, "AdaptProbe") > 0;
            if (activeSession != null && !activeSession.isEnded()) {
                stored.putAll(activeSession.getData().all());
            }
        } finally {
            lock.unlock();
        }
        // 存量树够完整（观测值 >=100 且有业务壳参数）就直接本地判定，不发起在线探测
        Map<String, CpeParam> observed = observedOnly(stored);
        if (!probeInFlight && observed.size() >= 100 && !modelProfileService.hasBizShell(observed)) {
            DeviceData data = new DeviceData();
            data.loadAll(observed);
            Object rootObj = device.get("root_node");
            String root = rootObj == null || String.valueOf(rootObj).isBlank()
                    ? BusinessPaths.detectRoot(data, "InternetGatewayDevice.") : String.valueOf(rootObj);
            Map<String, Object> detected = capabilityDetector.detect(data, root);
            String wifiSpec = str(declared.get("wifiSpec"));
            boolean wifiWanted = wifiSpec != null && !wifiSpec.isBlank()
                    && !wifiSpec.toLowerCase(Locale.ROOT).contains("无")
                    && !wifiSpec.toLowerCase(Locale.ROOT).contains("none");
            List<String> dBands = detected.get("wifiBands") instanceof List<?> l
                    ? (List<String>) l : List.of();
            if (wifiWanted && dBands.isEmpty() && capabilityDetector.hasWifiNodes(data)) {
                Logs.info(Logs.Module.CPE_PUSH, "存量树 WiFi 参数无值，转在线探测补采", "sn", sn);
            } else {
                Map<String, Object> out = new LinkedHashMap<>(
                        capabilityDetector.check(declared, detected, data, root));
                out.put("collectStatus", "success");
                out.put("collectInterrupted", false);
                out.put("rootNode", root);
                return Result.ok(out);
            }
        }
        modelProfileService.clearBadParams(sn);
        // 复用在跑/排队的 AdaptProbe（覆写申报参数），否则新建
        boolean reusedExisting = false;
        lock.lock();
        long taskId;
        try {
            taskId = store.findActiveTaskId(sn, "AdaptProbe");
            if (taskId > 0) {
                store.updateTaskParams(taskId, toJson(declared));
                reusedExisting = true;
            } else {
                taskId = taskService.createTask(sn, "AdaptProbe", declared, "console");
            }
        } finally {
            lock.unlock();
        }
        if (reusedExisting) {
            taskService.wakeIfIdle(sn, taskId);
        }
        // 等待时长：有活会话等久点；离线但有 CR 地址短等建链；都没有不等待
        CwmpSession probeSession = cwmpService.findSessionBySn(sn);
        String crUrl = str(device.get("connection_request_url"));
        int waitSec = probeSession == null || probeSession.isEnded()
                ? (crUrl == null || crUrl.isBlank() ? 0 : Math.min(35, props.getCollectTimeoutSeconds()))
                : Math.min(260, Math.max(props.getCollectTimeoutSeconds(), 120));
        Map<String, Object> task = waitSec > 0
                ? taskService.awaitTask(taskId, waitSec) : store.getTask(taskId);
        if (task == null) {
            throw new BusinessException(500, "能力测试任务不存在");
        }
        String status = str(task.get("status"));
        // 回参判定用最新数据：存量 + 活跃会话合并，重算 root/detect
        Map<String, CpeParam> latestParams = new LinkedHashMap<>(store.loadParams(sn));
        CwmpSession curSession = cwmpService.findSessionBySn(sn);
        if (curSession != null && !curSession.isEnded()) {
            latestParams.putAll(curSession.getData().all());
        }
        DeviceData latestData = new DeviceData();
        latestData.loadAll(latestParams);
        String root = BusinessPaths.detectRoot(latestData, "InternetGatewayDevice.");
        Map<String, Object> detected = capabilityDetector.detect(latestData, root);
        Map<String, Object> out = new LinkedHashMap<>();
        if ("success".equals(status)) {
            out.putAll(capabilityDetector.check(declared, detected, latestData, root));
            out.put("collectStatus", latestParams.isEmpty() ? "empty" : "success");
            out.put("collectInterrupted", false);
            out.put("rootNode", root);
        } else if ("fail".equals(status)) {
            out.put("checks", List.of());
            out.put("probes", List.of());
            out.put("detected", detected);
            out.put("collectStatus", "fail");
            out.put("collectInterrupted", true);
            out.put("reasons", List.of(str(task.get("fault_string"))));
            out.put("supported", false);
        } else {
            out.put("checks", List.of());
            out.put("probes", List.of());
            out.put("detected", detected);
            out.put("collectStatus", "queued");
            out.put("collectInterrupted", true);
            out.put("reasons", List.of("running".equals(status)
                    ? "设备探测任务仍在后台执行中，请稍等片刻重试"
                    : "设备当前无活跃会话，任务已排队，等设备下一轮上报自动执行，请稍后重试"));
            out.put("supported", false);
        }
        out.put("taskId", taskId);
        return Result.ok(out);
    }

    private String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }

    @RequiresPermission("model:update")
    @PostMapping("/{sn}/adaptation/save")
    public Result<Map<String, Object>> adaptSave(@PathVariable String sn,
                                                 @RequestBody Map<String, Object> declared) {
        requireOnu(sn, "operate");
        Map<String, Object> device;
        try {
            device = store.findDevice(sn);
        } catch (Exception e) {
            throw new BusinessException(404, "设备不存在");
        }
        // 锁内取参数 + 会话数据；探测还在跑/排队时拒绝保存（半截树入库会污染机型库）
        ReentrantLock lock = cwmpService.lockFor(sn);
        lock.lock();
        boolean probeInFlight;
        Map<String, CpeParam> params;
        Map<String, CpeParam> sessionParams;
        try {
            CwmpSession session = cwmpService.findSessionBySn(sn);
            probeInFlight = hasActiveSessionProbe(session)
                    || store.countActiveTasks(sn, "AdaptProbe") > 0;
            params = new LinkedHashMap<>(store.loadParams(sn));
            sessionParams = session != null && !session.isEnded()
                    ? new LinkedHashMap<>(session.getData().all()) : null;
            if (sessionParams != null) {
                params.putAll(sessionParams);
            }
        } finally {
            lock.unlock();
        }
        if (probeInFlight) {
            throw new BusinessException(400, "设备能力探测仍在排队或执行中，请等待采集完成后再保存入库");
        }
        // 树完整度：观测参数 >=20 且有业务壳参数，否则禁止入库
        Map<String, CpeParam> observed = observedOnly(params);
        if (observed.size() < 20 || modelProfileService.hasBizShell(observed)) {
            throw new BusinessException(400, "设备参数树尚未采集完整（未观测到完整业务参数），请先执行能力测试完成后再保存");
        }
        DeviceData data = new DeviceData();
        data.loadAll(observed);
        Object rootObj = device.get("root_node");
        String root = rootObj == null || String.valueOf(rootObj).isBlank()
                ? BusinessPaths.detectRoot(data, "InternetGatewayDevice.") : String.valueOf(rootObj);
        Map<String, Object> detected = new java.util.HashMap<>(modelCapabilities(data, root));
        // 申报能力校验不过就禁止入库
        if (declared != null && !declared.isEmpty()) {
            Map<String, Object> check = capabilityDetector.check(declared, detected, data, root);
            if (!Boolean.TRUE.equals(check.get("supported"))) {
                List<String> reasons = check.get("reasons") instanceof List<?> l
                        ? (List<String>) l : List.of("能力校验未通过");
                throw new BusinessException(400, "能力测试未通过，禁止保存入库：" + String.join("；", reasons));
            }
        }
        long modelId = modelProfileService.saveTemplate(sn, declared, detected, sessionParams);
        cwmpService.evictQueuedTasks(sn, "AdaptProbe");
        return Result.ok(Map.of(
                "templateLibId", modelId,
                "modelKey", CpeStore.buildModelKey(str(device.get("product_class")),
                        str(device.get("software_version")))));
    }

    private Map<String, Object> modelCapabilities(DeviceData data, String root) {
        return new LinkedHashMap<>(capabilityDetector.detect(data, root));
    }

    private Map<String, Object> sessionInfo(String sn, Map<String, Object> row) {
        CwmpSession session = cwmpService.findSessionBySn(sn);
        Map<String, Object> out = new LinkedHashMap<>();
        boolean online = "online".equals(row.get("status"));
        out.put("online", online && session != null);
        out.put("state", session == null ? 0 : session.getState());
        out.put("pendingCount", store.countQueued(sn));
        out.put("lastContactTime", fmtMs(row.get("last_inform_ms")));
        return out;
    }

    /** snake_case 行转 camelCase */
    private Map<String, Object> camel(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            String[] parts = k.split("_");
            StringBuilder sb = new StringBuilder(parts[0]);
            for (int i = 1; i < parts.length; i++) {
                if (!parts[i].isEmpty()) {
                    sb.append(Character.toUpperCase(parts[i].charAt(0)))
                            .append(parts[i].substring(1));
                }
            }
            if ("manufacturer".equals(k) && v instanceof String s) {
                String label = BrandName.label(s);
                v = label != null ? label : BrandName.text(s);
            }
            out.put(sb.toString(), v);
        });
        return out;
    }

    private String labelOf(String type) {
        return switch (type == null ? "" : type) {
            case "Reboot" -> "重启设备";
            case "FactoryReset" -> "恢复出厂";
            case "SetParameterValues" -> "下发参数";
            case "GetParameterValues" -> "读取参数";
            case "GetParameterNames" -> "探测参数树";
            case "AddObject" -> "添加节点";
            case "DeleteObject" -> "删除节点";
            case "Download" -> "固件下发";
            case "RefreshBusiness" -> "业务参数采集";
            case "AdaptProbe" -> "机型能力测试";
            case "GetRPCMethods" -> "查询支持的RPC";
            default -> type;
        };
    }

    private String uptimeText(String seconds) {
        if (seconds == null || seconds.isBlank()) {
            return null;
        }
        try {
            long s = (long) Double.parseDouble(seconds.trim());
            long d = s / 86400;
            long h = s % 86400 / 3600;
            long m = s % 3600 / 60;
            if (d > 0) {
                return d + "天" + h + "小时" + m + "分";
            }
            if (h > 0) {
                return h + "小时" + m + "分";
            }
            return m + "分钟";
        } catch (NumberFormatException e) {
            return seconds;
        }
    }

    private String fmtMs(Object o) {
        if (!(o instanceof Number n)) {
            return null;
        }
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                .format(new java.util.Date(n.longValue()));
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
