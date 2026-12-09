package com.phone.module.service;

import java.util.List;
import java.util.Map;
import com.phone.module.domain.AiPersonaProfile;

/**
 * 人员 AI 侧写Service接口
 *
 * @author phone
 * @date 2026-12-08
 */
public interface IAiPersonaService
{
    /**
     * 查询某抖音号的侧写结果，没有侧写过返回 null。
     */
    public AiPersonaProfile selectByDouyinId(String douyinId);

    /**
     * 批量查询侧写状态：douyinId -> status（0生成中 1已完成 2失败）。
     */
    public Map<String, String> selectStatusMap(List<String> douyinIds);

    /**
     * 生成前置处理：写入“生成中”状态。正在生成中（3 分钟内）返回 false。
     */
    public boolean prepareGenerate(String douyinId);

    /**
     * 异步生成侧写，异常写入失败状态，不抛给调用方。
     */
    public void runGenerate(String douyinId);

    /**
     * 删除某抖音号的侧写结果。
     */
    public void deleteByDouyinId(String douyinId);
}
