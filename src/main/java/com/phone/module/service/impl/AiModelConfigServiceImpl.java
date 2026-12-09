package com.phone.module.service.impl;

import java.util.List;
import com.phone.common.utils.DateUtils;
import com.phone.common.utils.SecurityUtils;
import com.phone.common.utils.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import com.phone.module.domain.AiModelConfig;
import com.phone.module.mapper.AiModelConfigMapper;
import com.phone.module.service.IAiModelConfigService;

/**
 * AI 模型配置Service业务层处理
 *
 * @author phone
 * @date 2026-12-08
 */
@Service
public class AiModelConfigServiceImpl implements IAiModelConfigService
{
    @Autowired
    private AiModelConfigMapper aiModelConfigMapper;

    @Override
    public AiModelConfig selectAiModelConfigById(Long id)
    {
        return aiModelConfigMapper.selectAiModelConfigById(id);
    }

    @Override
    public List<AiModelConfig> selectAiModelConfigList(AiModelConfig aiModelConfig)
    {
        return aiModelConfigMapper.selectAiModelConfigList(aiModelConfig);
    }

    @Override
    public AiModelConfig selectEnabledConfig()
    {
        return aiModelConfigMapper.selectEnabledConfig();
    }

    @Override
    public int insertAiModelConfig(AiModelConfig aiModelConfig)
    {
        aiModelConfig.setCreateTime(DateUtils.getNowDate());
        aiModelConfig.setCreateBy(currentUsername());
        applyDefaults(aiModelConfig);
        return aiModelConfigMapper.insertAiModelConfig(aiModelConfig);
    }

    @Override
    public int updateAiModelConfig(AiModelConfig aiModelConfig)
    {
        aiModelConfig.setUpdateBy(currentUsername());
        applyDefaults(aiModelConfig);
        return aiModelConfigMapper.updateAiModelConfig(aiModelConfig);
    }

    @Override
    public int deleteAiModelConfigByIds(Long[] ids)
    {
        return aiModelConfigMapper.deleteAiModelConfigByIds(ids);
    }

    private void applyDefaults(AiModelConfig config)
    {
        if (StringUtils.isBlank(config.getProvider()))
        {
            config.setProvider("deepseek");
        }
        if (StringUtils.isBlank(config.getBaseUrl()))
        {
            config.setBaseUrl("https://api.deepseek.com");
        }
        if (StringUtils.isBlank(config.getModel()))
        {
            config.setModel("deepseek-chat");
        }
        if (StringUtils.isBlank(config.getEnabled()))
        {
            config.setEnabled("0");
        }
        if (config.getTemperature() == null)
        {
            config.setTemperature(0.7D);
        }
        if (config.getMaxTokens() == null)
        {
            config.setMaxTokens(1600);
        }
        if (config.getTimeoutSeconds() == null)
        {
            config.setTimeoutSeconds(90);
        }
    }

    private String currentUsername()
    {
        try
        {
            return SecurityUtils.getUsername();
        }
        catch (Exception ignored)
        {
            return "system";
        }
    }
}
