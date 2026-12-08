/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.controller;

import com.PilotACS.cpe.cloud.CloudModelSyncService;
import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.util.BatchSnUtils;
import com.PilotACS.cpe.model.BrandName;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.service.BusinessPaths;
import com.PilotACS.cpe.service.BusinessSnapshotService;
import com.PilotACS.cpe.service.DeviceAdminService;
import com.PilotACS.cpe.service.DispatchService;
import com.PilotACS.cpe.service.ModelProfileService;
import com.PilotACS.cpe.service.TaskService;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.result.Result;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.RequiresPermission;
import com.PilotACS.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 设备管理接口（前端 web/src/api/device.js） */
@RestController
@RequestMapping("/device")
@RequiresPermission("device:view")
@RequiredArgsConstructor
public class DeviceController {

    private static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_EXPORT_ROWS = 5000;
    private static final Pattern HOST_PATTERN = Pattern.compile("^[A-Za-z0-9._:\\-]{1,255}$");
    private static final Set<String> ALLOWED_RPCS = Set.of(
            "Reboot", "FactoryReset", "GetParameterValues", "GetParameterNames",
            "SetParameterValues", "AddObject", "DeleteObject", "Download", "GetRPCMethods",
            "RefreshBusiness");
    private static final Set<String> ALLOWED_DOWNLOAD_FILE_TYPES = Set.of(
            "1 Firmware Upgrade Image", "2 Web Content", "3 Vendor Configuration File");
    private static final DateTimeFormatter EXPORT_TIME_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    /** 排序键白名单 */
    private static final Map<String, String> SORT_COLUMNS = Map.of(
            "manufacturer", "manufacturer",
            "productClass", "product_class",
            "hardwareVersion", "hardware_version",
            "softwareVersion", "software_version",
            "createdAt", "created_at",
            "lastContactTime", "last_inform_ms");

    private final CpeStore store;
    private final CpeProperties props;
    private final CwmpService cwmpService;
    private final TaskService taskService;
    private final DispatchService dispatchService;
    private final BusinessSnapshotService snapshotService;
    private final ModelProfileService modelProfileService;
    private final DeviceAdminService deviceAdminService;
    private final com.PilotACS.cpe.service.DeviceSipService deviceSipService;
    private final com.PilotACS.template.exec.IntentDeliveryService intentDeliveryService;
    private final com.PilotACS.service.SysOperLogService operLogService;

    /** 凭据读取授权：超管或具备 device:update 权限 */
    private boolean canViewDeviceSecrets(String sn) {
        LoginUser u = UserContext.get();
        if (u == null) {
            return false;
        }
        if (u.isSuperAdmin()) {
            return true;
        }
        return u.getPermissions() != null && u.getPermissions().contains("device:update");
    }

    private boolean isAdmin(LoginUser user) {
        return user != null && user.isAdmin();
    }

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
        if (optic != null && !optic.isBlank()) {
            String opt = optic.trim().toLowerCase(Locale.ROOT);
            if ("ok".equals(opt) || "none".equals(opt)) {
                Set<String> withOptic = store.findSnsWithOpticalData();
                if ("ok".equals(opt)) {
                    if (withOptic.isEmpty()) {
                        return Result.ok(Map.of("items", List.of(), "total", 0));
                    }
                    where.append(" AND sn IN (");
                    int idx = 0;
                    for (String s : withOptic) {
                        where.append(idx++ == 0 ? "?" : ",?");
                        args.add(s);
                    }
                    where.append(")");
                } else if (!withOptic.isEmpty()) {
                    where.append(" AND sn NOT IN (");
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

        List<String> pageSns = rows.stream().map(r -> str(r.get("sn"))).filter(s -> s != null && !s.isBlank()).toList();
        Map<String, Map<String, String>> bizBatch = store.loadBizParamsBatch(pageSns);

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = camel(row);
            String rowSn = str(row.get("sn"));
            item.put("online", "online".equals(row.get("status")));
            item.put("ispText", IspVariant.text(str(row.get("isp"))));
            Map<String, Object> matched = modelProfileService.resolveMatchedModel(row);
            item.put("adapted", matched != null);
            item.put("adaptedSource", adaptedSource(matched));
            item.put("lastContactTime", fmtMs(row.get("last_inform_ms")));
            Map<String, String> bizParams = bizBatch.getOrDefault(rowSn, Map.of());
            Map<String, Object> biz = new LinkedHashMap<>();
            String oui = str(row.get("oui"));
            biz.put("title", (oui == null || oui.isBlank() ? "" : oui + "-") + rowSn);
            biz.put("mac", pickDeviceMac(bizParams));
            biz.put("ponType", BusinessSnapshotService.resolvePonType(bizParams));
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

    /** 导出设备台账 CSV（补齐前端 GET /device/export 契约，最多 5000 条，无 BOM，防 CSV 公式注入） */
    @RequiresPermission("device:update")
    @GetMapping("/export")
    public Result<Map<String, Object>> export(@RequestParam(required = false) String sns,
                                              @RequestParam(required = false) String sn,
                                              @RequestParam(required = false) String isp,
                                              @RequestParam(required = false) String deviceType,
                                              @RequestParam(required = false) String roomNo) {
        List<Map<String, Object>> rows;
        if (sns != null && !sns.isBlank()) {
            List<String> requested = BatchSnUtils.normalizeBatchSns(
                    java.util.Arrays.asList(sns.split(",")), MAX_EXPORT_ROWS);
            Map<String, Map<String, Object>> bySn = store.findDevicesBatch(requested);
            rows = new ArrayList<>();
            for (String s : requested) {
                Map<String, Object> r = bySn.get(s);
                if (r != null) {
                    rows.add(r);
                }
            }
        } else {
            StringBuilder where = new StringBuilder(" WHERE 1=1");
            List<Object> args = new ArrayList<>();
            buildFilterWhere(where, args, sn, isp, deviceType, roomNo);
            rows = store.pageDevices(where.toString(), args.toArray(), "last_inform_ms DESC", 0, MAX_EXPORT_ROWS);
        }
        StringBuilder csv = new StringBuilder();
        csv.append("SN,OUI,厂商,型号,硬件版本,软件版本,运营商,状态,房间号,备注,最后上报时间\r\n");
        for (Map<String, Object> r : rows) {
            String mfr = str(r.get("manufacturer"));
            String mfrLabel = mfr == null ? "" : (BrandName.label(mfr) != null ? BrandName.label(mfr) : BrandName.text(mfr));
            csv.append(csvCell(str(r.get("sn")))).append(',')
                    .append(csvCell(str(r.get("oui")))).append(',')
                    .append(csvCell(mfrLabel)).append(',')
                    .append(csvCell(str(r.get("product_class")))).append(',')
                    .append(csvCell(str(r.get("hardware_version")))).append(',')
                    .append(csvCell(str(r.get("software_version")))).append(',')
                    .append(csvCell(IspVariant.text(str(r.get("isp"))))).append(',')
                    .append(csvCell("online".equals(r.get("status")) ? "在线" : "离线")).append(',')
                    .append(csvCell(str(r.get("room_no")))).append(',')
                    .append(csvCell(str(r.get("remark")))).append(',')
                    .append(csvCell(fmtMs(r.get("last_inform_ms")))).append("\r\n");
        }
        String fileName = "devices_" + EXPORT_TIME_FMT.format(LocalDateTime.now()) + ".csv";
        operLogService.log("设备", "导出设备台账", "条数=" + rows.size());
        return Result.ok(Map.of("fileName", fileName, "content", csv.toString(), "count", rows.size()));
    }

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

    /** 选取光猫自身 MAC（优先 DeviceInfo / WAN，严格排除下挂终端 Hosts / AssociatedDevice） */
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
            } else if (other == null) {
                other = e.getValue();
            }
        }
        return wan != null ? wan : other;
    }

    @GetMapping("/stat")
    public Result<Map<String, Integer>> stat() {
        return Result.ok(store.deviceStat());
    }

    @GetMapping("/online")
    public Result<List<Map<String, Object>>> online() {
        List<Map<String, Object>> visible = new ArrayList<>();
        List<String> sns = new ArrayList<>();
        for (Map<String, Object> row : store.onlineDevices()) {
            String sn = str(row.get("sn"));
            visible.add(row);
            sns.add(sn);
        }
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
        Map<String, Object> row = store.findDevice(sn);
        if (row == null) {
            throw new BusinessException(404, "设备不存在");
        }
        Map<String, Object> device = camel(row);
        device.put("connectionRequestUrl", row.get("connection_request_url"));
        device.put("cwmpVersion", row.get("cwmp_version"));
        device.put("lastContactTime", fmtMs(row.get("last_inform_ms")));
        device.put("ispText", IspVariant.text(str(row.get("isp"))));
        Map<String, Object> matched = modelProfileService.resolveMatchedModel(row);
        device.put("adapted", matched != null);
        device.put("adaptedModelKey", matched == null ? null : matched.get("model_key"));
        device.put("adaptedSource", adaptedSource(matched));
        return Result.ok(Map.of("device", device, "session", sessionInfo(sn, row)));
    }

    private static String adaptedSource(Map<String, Object> matched) {
        if (matched == null) {
            return null;
        }
        return CloudModelSyncService.SOURCE_SN.equals(matched.get("source_sn"))
                ? CloudModelSyncService.SOURCE_SN : "builtin";
    }

    @GetMapping("/{sn}/status")
    public Result<Map<String, Object>> status(@PathVariable String sn) {
        Map<String, Object> row = store.findDevice(sn);
        if (row == null) {
            throw new BusinessException(404, "设备不存在");
        }
        return Result.ok(sessionInfo(sn, row));
    }

    @RequiresPermission("device:update")
    @PostMapping("/{sn}/remark")
    public Result<Void> remark(@PathVariable String sn, @RequestBody Map<String, Object> body) {
        if (store.findDevice(sn) == null) {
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
        cmds.put("list-methods", "GetRPCMethods");
        cmds.put("probe", "GetRPCMethods");
        return Result.ok(cmds);
    }

    @GetMapping("/rpc/progress-labels")
    public Result<Map<String, Object>> progressLabels() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String rpc : List.of("Reboot", "FactoryReset", "SetParameterValues", "Download",
                "RefreshBusiness", "GetParameterValues", "GetParameterNames",
                "AddObject", "DeleteObject", "GetRPCMethods", "Custom")) {
            out.put(rpc, Map.of("running", "正在下发 " + rpc, "success", rpc + " 已完成", "fail", rpc + " 失败"));
        }
        out.put("default", Map.of("running", "正在下发", "success", "已完成", "fail", "下发失败"));
        return Result.ok(out);
    }

    @GetMapping("/tasks/active")
    public Result<Map<String, Object>> activeTasks(@RequestParam(required = false) String sns) {
        List<String> list = BatchSnUtils.batchSns(sns);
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
            snInfo.put("rpcPending", rawTasks.size());
            out.put(sn, snInfo);
        }
        return Result.ok(out);
    }

    @RequiresPermission("device:update")
    @PostMapping("/dispatch")
    public Result<Map<String, Object>> dispatch(@RequestBody Map<String, Object> body) {
        List<String> sns = BatchSnUtils.batchSns(body.get("sns"));
        Map<String, Object> normalized = new LinkedHashMap<>(body);
        normalized.put("sns", sns);
        Map<String, Object> out = dispatchService.dispatch(normalized);
        operLogService.log("设备", "直发下发（不走工单）",
                "设备=" + sns + "，受理成功=" + out.get("submitted") + "，失败=" + out.get("failed"));
        return Result.ok(out);
    }

    @RequiresPermission("device:update")
    @PostMapping("/{sn}/rpc/{rpcName}")
    public Result<Map<String, Object>> dispatchRpc(@PathVariable String sn,
                                                   @PathVariable String rpcName,
                                                   @RequestBody(required = false) Map<String, Object> args) {
        if (rpcName == null || rpcName.isBlank()) {
            throw new BusinessException(400, "缺少 RPC 方法名");
        }
        if ("Custom".equals(rpcName)) {
            if (!isAdmin(UserContext.get())) {
                throw new BusinessException(403, "仅管理员允许下发 Custom RPC");
            }
        } else if (!ALLOWED_RPCS.contains(rpcName)) {
            throw new BusinessException(400, "不支持的 RPC 方法: " + rpcName);
        }
        Map<String, Object> params = args == null ? Map.of() : args;
        boolean managementWrite = intentDeliveryService.requiresManagementAdmin(sn, rpcName, params);
        if (managementWrite && !isAdmin(UserContext.get())) {
            throw new BusinessException(403, "管理路径或未知 WAN 的低级 RPC 仅允许管理员执行");
        }
        if ("Download".equals(rpcName)) {
            String url = str(params.get("url"));
            if (url == null || (!url.startsWith("http://") && !url.startsWith("https://"))) {
                throw new BusinessException(400, "Download url 必须以 http:// 或 https:// 开头");
            }
            String fileType = str(params.get("fileType"));
            if (fileType != null && !fileType.isBlank() && !ALLOWED_DOWNLOAD_FILE_TYPES.contains(fileType)) {
                throw new BusinessException(400, "不支持的 Download fileType: " + fileType);
            }
        }
        String operator = UserContext.get() == null ? "console" : UserContext.get().getUsername();
        long taskId = taskService.createTask(sn, rpcName, params, operator);
        if (managementWrite) {
            operLogService.log("设备", "管理员管理路径RPC", "sn=" + sn + "，RPC=" + rpcName + "，任务=" + taskId);
        }
        String action = switch (rpcName) {
            case "Reboot" -> "重启设备";
            case "FactoryReset" -> "恢复出厂设置";
            default -> "下发RPC " + rpcName;
        };
        operLogService.log("设备", action, "sn=" + sn + "，任务=" + taskId);
        return Result.ok(Map.of("queued", true, "taskId", taskId));
    }

    /** IPPing 诊断（补齐前端 POST /device/{sn}/diagnostics/ping 契约，按 TR-098 / TR-181 自动选路径） */
    @PostMapping("/{sn}/diagnostics/ping")
    public Result<Map<String, Object>> pingDiagnostics(@PathVariable String sn,
                                                       @RequestBody Map<String, Object> body) {
        String host = body == null || body.get("host") == null ? "" : String.valueOf(body.get("host")).trim();
        if (host.isEmpty() || !HOST_PATTERN.matcher(host).matches()) {
            throw new BusinessException(400, "目标地址不合法，请输入有效的 IP 或域名");
        }
        Map<String, Object> device = store.findDevice(sn);
        if (device == null) {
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
        List<Map<String, Object>> values = List.of(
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
        Map<String, Object> out = deviceAdminService.queryAdminAccount(sn);
        operLogService.log("设备", "查询超管密码",
                "sn=" + sn + "，结果=" + out.get("status") + "，账号数="
                        + (out.get("accounts") == null ? 0 : ((java.util.List<?>) out.get("accounts")).size()));
        return Result.ok(out);
    }

    @GetMapping("/{sn}/telnet")
    public Result<Map<String, Object>> telnetStatus(@PathVariable String sn) {
        return Result.ok(deviceAdminService.telnetStatus(sn));
    }

    @RequiresPermission("device:update")
    @PostMapping("/{sn}/telnet")
    public Result<Map<String, Object>> telnetSwitch(@PathVariable String sn,
                                                    @RequestBody Map<String, Object> body) {
        boolean enabled = Boolean.parseBoolean(str(body.get("enabled")));
        Boolean wanAccess = body.get("wanAccess") == null ? null
                : Boolean.parseBoolean(str(body.get("wanAccess")));
        Map<String, Object> out = deviceAdminService.setTelnet(sn, enabled, wanAccess);
        String status = str(out.get("status"));
        operLogService.log("设备", enabled ? "开启 Telnet" : "关闭 Telnet",
                "sn=" + sn + "，结果=" + status
                        + (wanAccess == null ? "" : "，WAN侧访问=" + wanAccess));
        if ("fail".equals(status) || "unsupported".equals(status)) {
            String msg = str(out.get("message"));
            return Result.fail(400, msg == null || msg.isBlank() ? "Telnet 设置失败" : msg);
        }
        return Result.ok(out);
    }

    @RequiresPermission("device:update")
    @GetMapping("/{sn}/telnet/credentials")
    public Result<Map<String, Object>> telnetCredentials(@PathVariable String sn) {
        Map<String, Object> out = deviceAdminService.telnetCredentials(sn);
        operLogService.log("设备", "查询 Telnet 凭据",
                "sn=" + sn + "，结果=" + out.get("status")
                        + (out.get("enableTaskId") != null ? "（已自动下发开启，任务=" + out.get("enableTaskId") + "）" : ""));
        return Result.ok(out);
    }

    /** 语音线路清单（所有角色均脱敏 SIP URI userinfo 密码，未获该设备操作权或无 device:update 权限时脱敏 SIP 密码） */
    @GetMapping("/{sn}/sip/lines")
    public Result<List<Map<String, Object>>> sipLines(@PathVariable String sn) {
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
        Map<String, Object> out = deviceSipService.submit(sn, body);
        operLogService.log("设备", "SIP 语音直发下发",
                "sn=" + sn + "，线路=" + out.get("lines")
                        + "，受理成功=" + out.get("submitted") + "，失败=" + out.get("failed"));
        return Result.ok(out);
    }

    /** 单条修改指定 WAN 连接（不删除其他 WAN，不初始化设备；端口绑定自动跨 WAN 互斥解绑） */
    @RequiresPermission("device:update")
    @PostMapping("/{sn}/wan/update")
    public Result<Map<String, Object>> updateWan(@PathVariable String sn,
                                                 @RequestBody Map<String, Object> body) {
        String operator = UserContext.get() == null ? "console" : UserContext.get().getUsername();
        Map<String, Object> out = intentDeliveryService.updateWanConnection(sn, body, operator);
        rebuildBusinessSnapshotQuietly(sn);
        operLogService.log("设备", "修改单条 WAN 连接",
                "sn=" + sn + "，路径=" + (body == null ? "" : str(body.get("path")))
                        + "，结果=" + (Boolean.TRUE.equals(out.get("success")) ? "成功" : out.get("error")));
        return Result.ok(out);
    }

    /** 单条删除指定 WAN 连接（禁止删除 TR069 管理通道） */
    @RequiresPermission("device:update")
    @PostMapping("/{sn}/wan/delete")
    public Result<Map<String, Object>> deleteWan(@PathVariable String sn,
                                                 @RequestBody Map<String, Object> body) {
        String path = body == null ? null : str(body.get("path"));
        if (path == null || path.isBlank()) {
            throw new BusinessException(400, "缺少 WAN 连接路径(path)");
        }
        String operator = UserContext.get() == null ? "console" : UserContext.get().getUsername();
        Map<String, Object> out = intentDeliveryService.deleteWanConnection(sn, path, operator);
        rebuildBusinessSnapshotQuietly(sn);
        operLogService.log("设备", "删除单条 WAN 连接",
                "sn=" + sn + "，路径=" + path
                        + "，结果=" + (Boolean.TRUE.equals(out.get("success")) ? "成功" : out.get("error")));
        return Result.ok(out);
    }

    /** 从最新 SQLite + 活跃会话内存重建并落盘 MySQL 业务快照，使前端 WAN 抽屉立即刷新 */
    private void rebuildBusinessSnapshotQuietly(String sn) {
        try {
            Map<String, Object> device = store.findDevice(sn);
            if (device == null) {
                return;
            }
            Map<String, CpeParam> merged = new LinkedHashMap<>();
            Map<String, CpeParam> stored = store.loadParams(sn);
            if (stored != null) {
                merged.putAll(stored);
            }
            CwmpSession live = cwmpService.findSessionBySn(sn);
            if (live != null && !live.isEnded()) {
                merged.putAll(live.getData().all());
            }
            if (merged.isEmpty()) {
                return;
            }
            Map<String, Object> snap = snapshotService.snapshot(device, merged, "success", null);
            store.saveSnapshot(sn, snapshotService.toJson(snap));
        } catch (Exception ignore) {
        }
    }

    @RequiresPermission("device:update")
    @PostMapping("/{sn}/params/set")
    public Result<Void> setParams(@PathVariable String sn, @RequestBody Map<String, Object> body) {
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

    /** 递归脱敏快照中全部密码/密钥字段及 SIP URI 密码段（按单设备 ACL + device:update 综合判定） */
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

    @SuppressWarnings("unchecked")
    private static void sanitizeSipUrisRecursive(Object node) {
        if (node instanceof Map<?, ?> rawMap) {
            Map<Object, Object> map = (Map<Object, Object>) rawMap;
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                Object val = entry.getValue();
                if (val instanceof Map<?, ?> || val instanceof List<?>) {
                    sanitizeSipUrisRecursive(val);
                } else if (val instanceof String s && !s.isEmpty()) {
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

    @SuppressWarnings("unchecked")
    private static void maskSecretsRecursive(Object node) {
        if (node instanceof Map<?, ?> rawMap) {
            Map<Object, Object> map = (Map<Object, Object>) rawMap;
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                Object keyObj = entry.getKey();
                Object val = entry.getValue();
                String key = keyObj == null ? "" : String.valueOf(keyObj);
                if (val instanceof Map<?, ?> || val instanceof List<?>) {
                    maskSecretsRecursive(val);
                } else if (val != null && !String.valueOf(val).isBlank()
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
        Map<String, Object> device = store.findDevice(sn);
        if (device == null) {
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
        List<String> requested = BatchSnUtils.batchSns(sns);
        LoginUser user = UserContext.get();
        Map<String, Object> out = new LinkedHashMap<>();
        boolean canReadSecrets = user != null && (user.isSuperAdmin()
                || (user.getPermissions() != null && user.getPermissions().contains("device:update")));
        Map<String, Map<String, Object>> devMap = store.findDevicesBatch(requested);
        Map<String, String> snapMap = store.findSnapshotsBatch(requested);
        for (String sn : requested) {
            Map<String, Object> device = devMap.get(sn);
            if (device == null) {
                out.put(sn, snapshotService.snapshot(Map.of("sn", sn), Map.of(), "empty", "设备不存在或未上报"));
                continue;
            }
            Map<String, Object> snap = snapshotService.readSnapshot(snapMap.get(sn));
            if (snap == null) {
                Map<String, CpeParam> params = store.loadParams(sn);
                snap = snapshotService.snapshot(device, params, params.isEmpty() ? "empty" : "success", null);
            }
            snapshotService.refreshTimes(snap, device);
            sanitizeSipUrisRecursive(snap);
            if (!canReadSecrets) {
                maskSecretsRecursive(snap);
            }
            out.put(sn, snap);
        }
        return Result.ok(out);
    }

    /** 实时采集业务参数（打开业务面板会自动触发，因此保持 device:view + view ACL，避免装维员打开即弹 403） */
    @PostMapping("/{sn}/business/collect")
    public Result<Map<String, Object>> collect(@PathVariable String sn) {
        Map<String, Object> device = store.findDevice(sn);
        if (device == null) {
            throw new BusinessException(404, "设备不存在");
        }
        CwmpSession active = cwmpService.findSessionBySn(sn);
        String crUrl = str(device.get("connection_request_url"));
        if ((active == null || active.isEnded()) && (crUrl == null || crUrl.isBlank())) {
            Map<String, CpeParam> params = store.loadParams(sn);
            Map<String, Object> snap = snapshotService.snapshot(device, params, "timeout",
                    "设备当前离线且无反向连接地址，已展示最近一次缓存快照");
            maskSnapshotSecretsIfReadOnly(sn, snap);
            return Result.ok(snap);
        }
        java.util.List<String> leaves = modelProfileService.bizRefreshNames(sn);
        long taskId = leaves.isEmpty()
                ? taskService.createTask(sn, "RefreshBusiness", Map.of("__summary", "采集设备业务参数"), "console")
                : taskService.createTask(sn, "GetParameterValues",
                        Map.of("names", leaves, "__summary", "采集设备业务参数（" + leaves.size() + "项）"), "console");
        Map<String, Object> task = taskService.awaitTask(taskId, props.getCollectTimeoutSeconds());
        String taskStatus = task == null ? null : str(task.get("status"));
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
