package com.phone.module.mapper;

import java.util.List;
import com.phone.module.domain.AiModelConfig;

/**
 * AI 模型配置Mapper接口
 *
 * @author phone
 * @date 2026-12-08
 */
public interface AiModelConfigMapper
{
    public AiModelConfig selectAiModelConfigById(Long id);

    public List<AiModelConfig> selectAiModelConfigList(AiModelConfig aiModelConfig);

    /** 取当前启用的配置，按更新时间倒序取第一条 */
    public AiModelConfig selectEnabledConfig();

    public int insertAiModelConfig(AiModelConfig aiModelConfig);

    public int updateAiModelConfig(AiModelConfig aiModelConfig);

    public int deleteAiModelConfigById(Long id);

    public int deleteAiModelConfigByIds(Long[] ids);
}
