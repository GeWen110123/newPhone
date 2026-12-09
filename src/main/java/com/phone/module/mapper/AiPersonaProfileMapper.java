package com.phone.module.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Param;
import com.phone.module.domain.AiPersonaProfile;

/**
 * 人员 AI 侧写Mapper接口
 *
 * @author phone
 * @date 2026-12-08
 */
public interface AiPersonaProfileMapper
{
    public AiPersonaProfile selectByDouyinId(String douyinId);

    public List<AiPersonaProfile> selectStatusByDouyinIds(@Param("douyinIds") List<String> douyinIds);

    public int insertAiPersonaProfile(AiPersonaProfile profile);

    public int updateAiPersonaProfile(AiPersonaProfile profile);

    public int deleteByDouyinId(String douyinId);
}
