package com.phone.module.domain;

import org.apache.commons.lang3.builder.ToStringBuilder;
import org.apache.commons.lang3.builder.ToStringStyle;
import com.phone.common.core.domain.BaseEntity;

/**
 * 人员 AI 侧写结果对象 ai_persona_profile
 *
 * 每个抖音号只保留一条记录，重复侧写覆盖上一次内容。
 *
 * @author phone
 * @date 2026-12-08
 */
public class AiPersonaProfile extends BaseEntity
{
    private static final long serialVersionUID = 1L;

    /** 主键ID */
    private Long id;

    /** 抖音号 */
    private String douyinId;

    /** 状态：0生成中 1已完成 2失败 */
    private String status;

    /** 侧写正文 */
    private String content;

    /** 生成所用模型 */
    private String model;

    /** 失败原因 */
    private String errorMsg;

    public Long getId()
    {
        return id;
    }

    public void setId(Long id)
    {
        this.id = id;
    }

    public String getDouyinId()
    {
        return douyinId;
    }

    public void setDouyinId(String douyinId)
    {
        this.douyinId = douyinId;
    }

    public String getStatus()
    {
        return status;
    }

    public void setStatus(String status)
    {
        this.status = status;
    }

    public String getContent()
    {
        return content;
    }

    public void setContent(String content)
    {
        this.content = content;
    }

    public String getModel()
    {
        return model;
    }

    public void setModel(String model)
    {
        this.model = model;
    }

    public String getErrorMsg()
    {
        return errorMsg;
    }

    public void setErrorMsg(String errorMsg)
    {
        this.errorMsg = errorMsg;
    }

    @Override
    public String toString()
    {
        return new ToStringBuilder(this, ToStringStyle.MULTI_LINE_STYLE)
            .append("id", getId())
            .append("douyinId", getDouyinId())
            .append("status", getStatus())
            .append("model", getModel())
            .append("createTime", getCreateTime())
            .append("updateTime", getUpdateTime())
            .toString();
    }
}
