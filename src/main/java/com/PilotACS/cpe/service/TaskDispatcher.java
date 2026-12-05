/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.redis.DeviceInfoCache;
import com.PilotACS.cpe.redis.RedisTaskQueue;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.log.Logs;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 任务派发器：消费 tr069:queue:rpc，对离线设备的排队任务发起 Connection Request 唤醒。 */
@Component
@RequiredArgsConstructor
public class TaskDispatcher implements RedisTaskQueue.DispatchHandler {

    private final CpeStore store;
    private final ConnectionRequestService connectionRequestService;
    private final DeviceInfoCache infoCache;

    @Override
    public ConnectionRequestService.KickResult dispatch(String sn, long taskId) {
        Map<String, Object> task = store.getTaskStatus(taskId);
        if (task == null || !"queued".equals(String.valueOf(task.get("status")))) {
            Logs.debug(Logs.Module.CPE_PUSH, "派发消息对应任务已失效，跳过唤醒", "sn", sn, "任务", taskId);
            return ConnectionRequestService.KickResult.NO_ROUTE;
        }
        return wakeNow(sn, taskId);
    }

    /** 查档案并反向唤醒 */
    public ConnectionRequestService.KickResult wakeNow(String sn, long taskId) {
        Map<String, Object> device = null;
        try {
            device = infoCache.get(sn);
            if (device == null || device.get("connection_request_url") == null) {
                device = store.findDevice(sn);
                if (device != null) {
                    infoCache.put(sn, device);
                }
            }
        } catch (Exception ignore) {
        }
        String crUrl = device == null ? null : str(device.get("connection_request_url"));
        if (crUrl == null || crUrl.isBlank()) {
            Logs.info(Logs.Module.CPE_PUSH, "无反向连接地址，等设备下次 Inform 装载任务", "sn", sn, "任务", taskId);
            return ConnectionRequestService.KickResult.NO_ROUTE;
        }
        Map<String, String> creds = store.findCrCredentials(sn);
        ConnectionRequestService.KickResult result = connectionRequestService.kick(sn, crUrl,
                creds.get("username"),
                creds.get("password"));
        Logs.info(Logs.Module.CPE_PUSH, "离线任务反向唤醒受理", "sn", sn, "任务", taskId, "结果", result);
        return result;
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
