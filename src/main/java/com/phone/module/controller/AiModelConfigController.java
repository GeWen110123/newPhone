package com.phone.module.controller;

import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.phone.common.annotation.Log;
import com.phone.common.core.controller.BaseController;
import com.phone.common.core.domain.AjaxResult;
import com.phone.common.core.page.TableDataInfo;
import com.phone.common.enums.BusinessType;
import com.phone.common.utils.StringUtils;
import com.phone.module.domain.AiModelConfig;
import com.phone.module.service.AiChatService;
import com.phone.module.service.IAiModelConfigService;

/**
 * AI 模型配置Controller
 *
 * 密钥配置属于敏感信息，整个控制器只允许管理员角色访问。
 *
 * @author phone
 * @date 2026-12-08
 */
@RestController
@RequestMapping("/module/aiConfig")
@PreAuthorize("@ss.hasRole('admin')")
public class AiModelConfigController extends BaseController
{
    @Autowired
    private IAiModelConfigService aiModelConfigService;

    @Autowired
    private AiChatService aiChatService;

    /**
     * 查询模型配置列表（密钥脱敏）
     */
    @GetMapping("/list")
    public TableDataInfo list(AiModelConfig aiModelConfig)
    {
        startPage();
        List<AiModelConfig> list = aiModelConfigService.selectAiModelConfigList(aiModelConfig);
        for (AiModelConfig config : list)
        {
            config.setApiKey(mask(config.getApiKey()));
        }
        return getDataTable(list);
    }

    /**
     * 获取配置详情（返回完整密钥，仅管理员编辑时使用）
     */
    @GetMapping(value = "/{id}")
    public AjaxResult getInfo(@PathVariable("id") Long id)
    {
        return AjaxResult.success(aiModelConfigService.selectAiModelConfigById(id));
    }

    /**
     * 新增配置
     *
     * 不打操作日志：请求体含明文密钥，写入 sys_oper_log 会造成泄露。
     */
    @PostMapping
    public AjaxResult add(@RequestBody AiModelConfig aiModelConfig)
    {
        AjaxResult invalid = validate(aiModelConfig, true);
        if (invalid != null)
        {
            return invalid;
        }
        return toAjax(aiModelConfigService.insertAiModelConfig(aiModelConfig));
    }

    /**
     * 修改配置：密钥留空表示沿用原密钥
     *
     * 同样不打操作日志，避免明文密钥进入操作日志。
     */
    @PutMapping
    public AjaxResult edit(@RequestBody AiModelConfig aiModelConfig)
    {
        if (aiModelConfig.getId() == null)
        {
            return AjaxResult.error("缺少配置ID");
        }
        AjaxResult invalid = validate(aiModelConfig, false);
        if (invalid != null)
        {
            return invalid;
        }
        if (isMasked(aiModelConfig.getApiKey()))
        {
            aiModelConfig.setApiKey(null);
        }
        return toAjax(aiModelConfigService.updateAiModelConfig(aiModelConfig));
    }

    /**
     * 删除配置
     */
    @Log(title = "AI模型配置", businessType = BusinessType.DELETE)
    @DeleteMapping("/{ids}")
    public AjaxResult remove(@PathVariable Long[] ids)
    {
        return toAjax(aiModelConfigService.deleteAiModelConfigByIds(ids));
    }

    /**
     * 测试连通性：未保存的配置直接测试，密钥留空时使用已保存的密钥。
     */
    @PostMapping("/test")
    public AjaxResult test(@RequestBody AiModelConfig aiModelConfig)
    {
        if (aiModelConfig.getId() != null && StringUtils.isBlank(aiModelConfig.getApiKey()))
        {
            AiModelConfig saved = aiModelConfigService.selectAiModelConfigById(aiModelConfig.getId());
            if (saved != null)
            {
                aiModelConfig.setApiKey(saved.getApiKey());
            }
        }
        if (StringUtils.isBlank(aiModelConfig.getApiKey()))
        {
            return AjaxResult.error("请填写调用密钥");
        }
        if (StringUtils.isBlank(aiModelConfig.getModel()))
        {
            return AjaxResult.error("请填写模型名称");
        }
        try
        {
            String reply = aiChatService.test(aiModelConfig);
            return AjaxResult.success("连接成功：" + abbreviate(reply, 80));
        }
        catch (Exception e)
        {
            return AjaxResult.error(abbreviate(StringUtils.isBlank(e.getMessage()) ? "连接失败" : e.getMessage(), 200));
        }
    }

    private AjaxResult validate(AiModelConfig config, boolean requireKey)
    {
        if (StringUtils.isBlank(config.getName()))
        {
            return AjaxResult.error("请填写配置名称");
        }
        if (StringUtils.isBlank(config.getBaseUrl()))
        {
            return AjaxResult.error("请填写接口地址");
        }
        if (StringUtils.isBlank(config.getModel()))
        {
            return AjaxResult.error("请填写模型名称");
        }
        if (requireKey && StringUtils.isBlank(config.getApiKey()))
        {
            return AjaxResult.error("请填写调用密钥");
        }
        return null;
    }

    private boolean isMasked(String apiKey)
    {
        return StringUtils.isNotBlank(apiKey) && apiKey.contains("****");
    }

    private String mask(String apiKey)
    {
        if (StringUtils.isBlank(apiKey))
        {
            return "";
        }
        String key = apiKey.trim();
        if (key.length() <= 10)
        {
            return "****";
        }
        return key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }

    private String abbreviate(String text, int max)
    {
        if (text == null)
        {
            return "";
        }
        String value = text.replaceAll("\\s+", " ").trim();
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }
}
