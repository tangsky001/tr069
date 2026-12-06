package com.PilotACS.cpe.cloud;

import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.result.Result;
import com.PilotACS.common.security.RequiresPermission;
import com.PilotACS.cpe.cloud.CloudModelParser.CatalogPage;
import com.PilotACS.cpe.cloud.CloudModelParser.ModelIdentity;
import com.PilotACS.cpe.cloud.CloudModelSyncService.SyncResult;
import com.PilotACS.cpe.store.CpeStore;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 开源版云端机型参数树：手动按设备拉取 + 云端目录查询（前端 web/src/api/device.js，统一 /api 前缀） */
@RestController
@RequiresPermission("device:view")
@RequiredArgsConstructor
public class CloudModelController {

    private final CpeStore store;
    private final CloudModelSyncService cloudModelSync;

    @RequiresPermission("device:update")
    @PostMapping("/device/{sn}/model-sync")
    public Result<SyncResult> sync(@PathVariable String sn) {
        Map<String, Object> row = store.findDevice(sn);
        if (row == null) {
            throw new BusinessException(404, "设备不存在");
        }
        ModelIdentity id = ModelIdentity.of(str(row.get("manufacturer")), str(row.get("product_class")),
                str(row.get("software_version")), str(row.get("isp")));
        SyncResult r = cloudModelSync.syncNow(id);
        Result<SyncResult> res = Result.ok(r);
        res.setMessage(r.message());
        return res;
    }

    @GetMapping("/models/cloud-catalog")
    public Result<CatalogPage> catalog(@RequestParam(required = false) String keyword,
                                       @RequestParam(required = false) String brand,
                                       @RequestParam(required = false) String isp,
                                       @RequestParam(defaultValue = "1") int page,
                                       @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(cloudModelSync.catalog(keyword, brand, isp, page, pageSize));
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
