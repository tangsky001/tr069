package com.PilotACS.biz.service;

import com.PilotACS.biz.entity.BizTemplate;
import com.PilotACS.biz.entity.BizTemplateExecution;
import com.PilotACS.biz.entity.BizTemplateItem;
import com.PilotACS.biz.mapper.BizTemplateExecutionMapper;
import com.PilotACS.biz.mapper.BizTemplateItemMapper;
import com.PilotACS.biz.mapper.BizTemplateMapper;
import com.PilotACS.biz.model.BizTemplateDetail;
import com.PilotACS.biz.model.BizTemplateItemInput;
import com.PilotACS.biz.model.BizTemplateItemView;
import com.PilotACS.biz.model.BizTemplateSaveRequest;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.template.model.TemplateFieldDefs;
import com.PilotACS.worklist.entity.Worklist;
import com.PilotACS.worklist.mapper.WorklistMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 业务模板服务 */
@Service
@RequiredArgsConstructor
public class BizTemplateService {

    private final BizTemplateMapper templateMapper;
    private final BizTemplateItemMapper itemMapper;
    private final BizTemplateExecutionMapper executionMapper;
    private final WorklistMapper worklistMapper;
    private final ConfigTemplateResolver templateResolver;
    private final ObjectMapper objectMapper;

    /** 业务模板列表，可按分组筛选与关键字搜索（批量查询消除 N+1） */
    public List<Map<String, Object>> list(String groupName, String keyword) {
        LambdaQueryWrapper<BizTemplate> query = new LambdaQueryWrapper<>();
        if (groupName != null && !groupName.isBlank()) {
            query.eq(BizTemplate::getGroupName, groupName.trim());
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            query.and(w -> w.like(BizTemplate::getName, kw)
                    .or().like(BizTemplate::getRemark, kw));
        }
        query.orderByDesc(BizTemplate::getUpdatedAt);
        List<BizTemplate> templates = templateMapper.selectList(query);
        if (templates.isEmpty()) {
            return List.of();
        }
        List<Long> tplIds = templates.stream().map(BizTemplate::getId).toList();
        List<BizTemplateItem> allItems = itemMapper.selectList(new LambdaQueryWrapper<BizTemplateItem>()
                .in(BizTemplateItem::getTemplateId, tplIds)
                .orderByAsc(BizTemplateItem::getItemOrder)
                .orderByAsc(BizTemplateItem::getId));
        Map<Long, List<BizTemplateItem>> itemsByTpl = new HashMap<>();
        Set<Long> cfgIds = new LinkedHashSet<>();
        for (BizTemplateItem item : allItems) {
            itemsByTpl.computeIfAbsent(item.getTemplateId(), k -> new ArrayList<>()).add(item);
            Long cfgId = parseKey(item.getTemplateKey());
            if (cfgId != null) {
                cfgIds.add(cfgId);
            }
        }
        Map<Long, Map<String, Object>> cfgMap = templateResolver.findViewsBatch(cfgIds);

        List<Map<String, Object>> views = new ArrayList<>(templates.size());
        for (BizTemplate template : templates) {
            List<BizTemplateItemView> items = toItemViews(itemsByTpl.getOrDefault(template.getId(), List.of()), cfgMap);
            Map<String, Object> tpl = new LinkedHashMap<>();
            tpl.put("id", template.getId());
            tpl.put("name", template.getName());
            tpl.put("groupName", template.getGroupName());
            tpl.put("remark", template.getRemark());
            tpl.put("enabled", template.getEnabled() != null && template.getEnabled());
            tpl.put("continueOnError", template.getContinueOnError() != null && template.getContinueOnError());
            tpl.put("createdAt", template.getCreatedAt());
            tpl.put("updatedAt", template.getUpdatedAt());
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("template", tpl);
            view.put("items", items);
            views.add(view);
        }
        return views;
    }

    /** 业务模板详情 */
    public BizTemplateDetail get(Long id) {
        BizTemplate template = templateMapper.selectById(id);
        if (template == null) {
            throw new BusinessException("业务模板不存在: " + id);
        }
        BizTemplateDetail detail = new BizTemplateDetail();
        detail.setId(template.getId());
        detail.setName(template.getName());
        detail.setGroupName(template.getGroupName());
        detail.setRemark(template.getRemark());
        detail.setEnabled(template.getEnabled());
        detail.setContinueOnError(template.getContinueOnError());
        detail.setCreatedAt(template.getCreatedAt());
        detail.setUpdatedAt(template.getUpdatedAt());
        detail.setItems(toItemViews(itemsOf(id)));
        return detail;
    }

    /** 业务模板的成员列表（原始行） */
    public List<BizTemplateItem> itemsOf(Long templateId) {
        return itemMapper.selectList(new LambdaQueryWrapper<BizTemplateItem>()
                .eq(BizTemplateItem::getTemplateId, templateId)
                .orderByAsc(BizTemplateItem::getItemOrder)
                .orderByAsc(BizTemplateItem::getId));
    }

    /** 成员视图 */
    public List<BizTemplateItemView> toItemViews(List<BizTemplateItem> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        Set<Long> cfgIds = new LinkedHashSet<>();
        for (BizTemplateItem item : items) {
            Long id = parseKey(item.getTemplateKey());
            if (id != null) {
                cfgIds.add(id);
            }
        }
        return toItemViews(items, templateResolver.findViewsBatch(cfgIds));
    }

    private List<BizTemplateItemView> toItemViews(List<BizTemplateItem> items,
                                                  Map<Long, Map<String, Object>> cfgMap) {
        List<BizTemplateItemView> views = new ArrayList<>();
        for (BizTemplateItem item : items) {
            BizTemplateItemView view = new BizTemplateItemView();
            view.setId(item.getId());
            view.setTemplateId(item.getTemplateId());
            view.setTemplateKey(item.getTemplateKey());
            view.setItemOrder(item.getItemOrder());
            view.setRemark(item.getRemark());
            view.setParams(readParams(item.getParams()));

            Long key = parseKey(item.getTemplateKey());
            Map<String, Object> cfg = key == null ? null : cfgMap.get(key);
            if (cfg == null) {
                view.setAvailable(false);
                view.setExecutable(false);
                view.setIssue("配置模板不存在或已删除: " + item.getTemplateKey());
            } else {
                view.setTemplateName(String.valueOf(cfg.get("name")));
                view.setCategory(String.valueOf(cfg.get("category")));
                view.setCategoryLabel(String.valueOf(cfg.get("categoryLabel")));
                view.setIntentSummary(String.valueOf(cfg.get("intentSummary")));
                boolean enabled = cfg.get("enabled") instanceof Boolean b && b;
                view.setAvailable(enabled);
                view.setExecutable(enabled);
                if (!enabled) {
                    view.setIssue("配置模板已停用");
                }
            }
            views.add(view);
        }
        return views;
    }

    /** 保存业务模板 */
    @Transactional
    public Map<String, Object> save(BizTemplateSaveRequest request) {
        if (request == null) {
            throw new BusinessException("提交内容不能为空");
        }
        String name = request.getName() == null ? "" : request.getName().trim();
        if (name.isEmpty()) {
            throw new BusinessException("业务模板名称不能为空");
        }
        boolean dup = templateMapper.selectCount(new LambdaQueryWrapper<BizTemplate>()
                .eq(BizTemplate::getName, name)
                .ne(request.getId() != null, BizTemplate::getId, request.getId())) > 0;
        if (dup) {
            throw new BusinessException("已存在同名业务模板: " + name);
        }

        BizTemplate template = request.getId() == null ? new BizTemplate() : templateMapper.selectById(request.getId());
        if (template == null) {
            throw new BusinessException("业务模板不存在: " + request.getId());
        }
        template.setName(name);
        template.setGroupName(request.getGroupName() == null ? "" : request.getGroupName().trim());
        template.setRemark(request.getRemark() == null ? "" : request.getRemark().trim());
        template.setEnabled(request.getEnabled() == null || request.getEnabled());
        template.setContinueOnError(request.getContinueOnError() != null && request.getContinueOnError());
        LocalDateTime now = LocalDateTime.now();
        if (request.getId() == null) {
            template.setCreatedAt(now);
            template.setUpdatedAt(now);
            templateMapper.insert(template);
        } else {
            template.setUpdatedAt(now);
            templateMapper.updateById(template);
            itemMapper.delete(new LambdaQueryWrapper<BizTemplateItem>()
                    .eq(BizTemplateItem::getTemplateId, template.getId()));
        }

        if (request.getItems() != null) {
            int order = 0;
            for (BizTemplateItemInput input : request.getItems()) {
                order++;
                String tplKey = input.getTemplateKey() == null ? "" : input.getTemplateKey().trim();
                if (tplKey.isEmpty()) {
                    throw new BusinessException("成员 " + order + " 未选择配置模板");
                }
                Long cfgId = parseKey(tplKey);
                Map<String, Object> cfg = cfgId == null ? null : templateResolver.findView(cfgId);
                if (cfg == null) {
                    throw new BusinessException(400, "成员 " + order + " 引用的配置模板不存在: " + tplKey);
                }
                String category = String.valueOf(cfg.get("category"));
                Map<String, String> normalizedParams = normalizeOverrideKeys(category, input.getParams(), order);

                BizTemplateItem item = new BizTemplateItem();
                item.setTemplateId(template.getId());
                item.setTemplateKey(tplKey);
                item.setItemOrder(input.getItemOrder() == null ? order : input.getItemOrder());
                item.setRemark(input.getRemark() == null ? "" : input.getRemark().trim());
                item.setParams(writeParams(normalizedParams));
                itemMapper.insert(item);
            }
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", template.getId());
        view.put("name", template.getName());
        view.put("itemCount", itemsOf(template.getId()).size());
        return view;
    }

    /** 大小写无关归一覆盖字段键（如 VLAN_ID -> vlan_id）并拦截非法字段名 */
    public static Map<String, String> normalizeOverrideKeys(String category, Map<String, String> raw, int order) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        Map<String, String> allowedLower = canonicalFieldKeys(category);
        for (Map.Entry<String, String> e : raw.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank()) {
                continue;
            }
            String k = e.getKey().trim();
            String canonical = allowedLower.get(k.toLowerCase(Locale.ROOT));
            if (canonical == null) {
                throw new BusinessException(400,
                        "成员 " + order + " 包含模板类型(" + category + ")不支持的覆盖字段: " + k);
            }
            if (e.getValue() != null) {
                out.put(canonical, e.getValue());
            }
        }
        return out;
    }

    public static Map<String, String> canonicalFieldKeys(String category) {
        Map<String, String> map = new LinkedHashMap<>();
        if (category == null) {
            return map;
        }
        for (Map<String, Object> def : TemplateFieldDefs.FIELD_DEFS) {
            if (category.equalsIgnoreCase(String.valueOf(def.get("category")))) {
                String key = String.valueOf(def.get("key"));
                map.put(key.toLowerCase(Locale.ROOT), key);
            }
        }
        return map;
    }

    /** 删除业务模板（运行中或存在待执行整包工单时阻止删除） */
    @Transactional
    public void delete(Long id) {
        if (templateMapper.selectById(id) == null) {
            throw new BusinessException("业务模板不存在: " + id);
        }
        Long runningExecs = executionMapper.selectCount(new LambdaQueryWrapper<BizTemplateExecution>()
                .eq(BizTemplateExecution::getTemplateId, id)
                .eq(BizTemplateExecution::getStatus, "running"));
        if (runningExecs != null && runningExecs > 0) {
            throw new BusinessException(400, "该业务模板存在正在运行的整包执行，请等待完成后再删除");
        }
        Long pendingOrders = worklistMapper.selectCount(new LambdaQueryWrapper<Worklist>()
                .in(Worklist::getStatus, "build", "standby", "reserve", "sending", "running")
                .like(Worklist::getParameters, "\"bizTemplateId\":\"" + id + "\""));
        if (pendingOrders != null && pendingOrders > 0) {
            throw new BusinessException(400, "该业务模板存在 " + pendingOrders + " 条未完结工单引用，请先处理后再删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<BizTemplateItem>()
                .eq(BizTemplateItem::getTemplateId, id));
        templateMapper.deleteById(id);
    }

    /** 下发前校验 */
    public List<String> validate(Long id) {
        List<String> problems = new ArrayList<>();
        BizTemplate template = templateMapper.selectById(id);
        if (template == null) {
            problems.add("业务模板不存在");
            return problems;
        }
        if (template.getEnabled() == null || !template.getEnabled()) {
            problems.add("业务模板已停用，不允许下发");
        }
        List<BizTemplateItem> items = itemsOf(id);
        if (items.isEmpty()) {
            problems.add("业务模板没有任何成员");
        }
        for (BizTemplateItem item : items) {
            Long key = parseKey(item.getTemplateKey());
            Map<String, Object> cfg = key == null ? null : templateResolver.findView(key);
            if (cfg == null) {
                problems.add("成员引用的配置模板不存在: " + item.getTemplateKey());
                continue;
            }
            if (!(cfg.get("enabled") instanceof Boolean b) || !b) {
                problems.add("成员配置模板已停用: " + cfg.get("name"));
            }
        }
        return problems;
    }

    private Long parseKey(String templateKey) {
        if (templateKey == null || templateKey.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(templateKey.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Map<String, String> readParams(String json) {
        Map<String, String> params = new LinkedHashMap<>();
        if (json == null || json.isBlank()) {
            return params;
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, Map.class);
            if (parsed != null) {
                parsed.forEach((k, v) -> {
                    if (k != null && v != null) {
                        params.put(k, String.valueOf(v));
                    }
                });
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "业务模板成员入参解析失败，已忽略", "原因", e.getMessage());
        }
        return params;
    }

    private String writeParams(Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(params);
        } catch (Exception e) {
            throw new BusinessException("成员入参序列化失败: " + e.getMessage());
        }
    }
}
