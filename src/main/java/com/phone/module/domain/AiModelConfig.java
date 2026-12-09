package com.phone.module.domain;

import org.apache.commons.lang3.builder.ToStringBuilder;
import org.apache.commons.lang3.builder.ToStringStyle;
import com.phone.common.annotation.Excel;
import com.phone.common.core.domain.BaseEntity;

/**
 * AI 模型配置对象 ai_model_config
 *
 * 保存 DeepSeek 等 OpenAI 兼容接口的密钥与模型参数，仅管理员可见可维护。
 *
 * @author phone
 * @date 2026-12-08
 */
public class AiModelConfig extends BaseEntity
{
    private static final long serialVersionUID = 1L;

    /** 主键ID */
    private Long id;

    /** 配置名称 */
    @Excel(name = "配置名称")
    private String name;

    /** 服务商标识 */
    @Excel(name = "服务商")
    private String provider;

    /** 接口地址 */
    @Excel(name = "接口地址")
    private String baseUrl;

    /** 调用密钥 */
    private String apiKey;

    /** 模型名称 */
    @Excel(name = "模型")
    private String model;

    /** 采样温度 */
    @Excel(name = "采样温度")
    private Double temperature;

    /** 最大输出 token */
    @Excel(name = "最大输出token")
    private Integer maxTokens;

    /** 请求超时秒数 */
    @Excel(name = "超时秒数")
    private Integer timeoutSeconds;

    /** 状态：0启用 1停用 */
    @Excel(name = "状态")
    private String enabled;

    public Long getId()
    {
        return id;
    }

    public void setId(Long id)
    {
        this.id = id;
    }

    public String getName()
    {
        return name;
    }

    public void setName(String name)
    {
        this.name = name;
    }

    public String getProvider()
    {
        return provider;
    }

    public void setProvider(String provider)
    {
        this.provider = provider;
    }

    public String getBaseUrl()
    {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl)
    {
        this.baseUrl = baseUrl;
    }

    public String getApiKey()
    {
        return apiKey;
    }

    public void setApiKey(String apiKey)
    {
        this.apiKey = apiKey;
    }

    public String getModel()
    {
        return model;
    }

    public void setModel(String model)
    {
        this.model = model;
    }

    public Double getTemperature()
    {
        return temperature;
    }

    public void setTemperature(Double temperature)
    {
        this.temperature = temperature;
    }

    public Integer getMaxTokens()
    {
        return maxTokens;
    }

    public void setMaxTokens(Integer maxTokens)
    {
        this.maxTokens = maxTokens;
    }

    public Integer getTimeoutSeconds()
    {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds)
    {
        this.timeoutSeconds = timeoutSeconds;
    }

    public String getEnabled()
    {
        return enabled;
    }

    public void setEnabled(String enabled)
    {
        this.enabled = enabled;
    }

    @Override
    public String toString()
    {
        return new ToStringBuilder(this, ToStringStyle.MULTI_LINE_STYLE)
            .append("id", getId())
            .append("name", getName())
            .append("provider", getProvider())
            .append("baseUrl", getBaseUrl())
            .append("model", getModel())
            .append("temperature", getTemperature())
            .append("maxTokens", getMaxTokens())
            .append("timeoutSeconds", getTimeoutSeconds())
            .append("enabled", getEnabled())
            .append("remark", getRemark())
            .append("createTime", getCreateTime())
            .append("updateTime", getUpdateTime())
            .toString();
    }
}
