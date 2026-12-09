package com.phone.module.service;

import java.util.List;
import com.phone.module.domain.AiModelConfig;

/**
 * AI 模型配置Service接口
 *
 * @author phone
 * @date 2026-12-08
 */
public interface IAiModelConfigService
{
    public AiModelConfig selectAiModelConfigById(Long id);

    public List<AiModelConfig> selectAiModelConfigList(AiModelConfig aiModelConfig);

    /**
     * 当前启用的模型配置，没有启用配置时返回 null。
     */
    public AiModelConfig selectEnabledConfig();

    public int insertAiModelConfig(AiModelConfig aiModelConfig);

    public int updateAiModelConfig(AiModelConfig aiModelConfig);

    public int deleteAiModelConfigByIds(Long[] ids);
}
