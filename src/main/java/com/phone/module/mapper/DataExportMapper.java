package com.phone.module.mapper;

import com.phone.module.domain.*;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 导出专用查询：不分页、不按发布者合并，不使用 AI 输入的条数限制。 */
public interface DataExportMapper {
    List<Account> selectAccounts(String douyinId);
    List<Video> selectVideos(@Param("douyinId") String douyinId, @Param("address") String address);
    List<AddressVideo> selectAddressVideos(@Param("douyinId") String douyinId, @Param("address") String address);
    List<AccountContent> selectInteractions(String douyinId);
    List<AddressAccountContent> selectAddressInteractions(@Param("douyinId") String douyinId,
                                                        @Param("address") String address);
    List<Comment> selectComments(@Param("douyinId") String douyinId, @Param("address") String address);
    List<AccountContent> selectFollowing(String douyinId);
    List<AccountContent> selectFans(String douyinId);
    List<AccountIp> selectIpHistory(String douyinId);
    AiPersonaProfile selectPersona(String douyinId);
}
