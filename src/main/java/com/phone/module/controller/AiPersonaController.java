package com.phone.module.controller;

import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.phone.common.annotation.Log;
import com.phone.common.core.controller.BaseController;
import com.phone.common.core.domain.AjaxResult;
import com.phone.common.enums.BusinessType;
import com.phone.common.utils.StringUtils;
import com.phone.module.domain.AiPersonaProfile;
import com.phone.module.domain.AiModelConfig;
import com.phone.module.service.IAiModelConfigService;
import com.phone.module.service.IAiPersonaService;

/**
 * 人员 AI 侧写Controller
 *
 * 侧写内容面向所有登录用户；生成依赖管理员在 AI 配置中启用的模型。
 *
 * @author phone
 * @date 2026-12-08
 */
@RestController
@RequestMapping("/module/persona")
public class AiPersonaController extends BaseController
{
    @Autowired
    private IAiPersonaService aiPersonaService;

    @Autowired
    private IAiModelConfigService aiModelConfigService;

    /**
     * 查询侧写结果与状态，没有侧写过返回 null
     */
    @GetMapping("/get")
    public AjaxResult get(@RequestParam String douyinId)
    {
        if (StringUtils.isBlank(douyinId))
        {
            return AjaxResult.error("抖音号不能为空");
        }
        return AjaxResult.success(aiPersonaService.selectByDouyinId(douyinId.trim()));
    }

    /**
     * 发起侧写：先写入生成中状态，再由异步任务调用模型。
     */
    @Log(title = "人员AI侧写", businessType = BusinessType.INSERT)
    @PostMapping("/generate")
    public AjaxResult generate(@RequestBody Map<String, String> body)
    {
        String douyinId = body == null ? null : body.get("douyinId");
        if (StringUtils.isBlank(douyinId))
        {
            return AjaxResult.error("抖音号不能为空");
        }
        AiModelConfig config = aiModelConfigService.selectEnabledConfig();
        if (config == null)
        {
            return AjaxResult.error("请先在 AI 配置中启用一个模型");
        }
        boolean accepted;
        try
        {
            accepted = aiPersonaService.prepareGenerate(douyinId.trim());
        }
        catch (IllegalArgumentException e)
        {
            return AjaxResult.error(e.getMessage());
        }
        if (!accepted)
        {
            return AjaxResult.success("该账号正在侧写中，请稍候");
        }
        aiPersonaService.runGenerate(douyinId.trim());
        AjaxResult result = AjaxResult.success("已开始侧写，生成完成后自动展示");
        result.put("model", config.getModel());
        return result;
    }

    /**
     * 查看当前是否已有可用模型配置（前端用于提示）
     */
    @GetMapping("/available")
    public AjaxResult available()
    {
        AiModelConfig config = aiModelConfigService.selectEnabledConfig();
        return AjaxResult.success(config != null);
    }
}
