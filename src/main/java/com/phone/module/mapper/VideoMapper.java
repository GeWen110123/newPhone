package com.phone.module.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Param;
import com.phone.module.domain.Video;

/**
 * videoMapper接口
 * 
 * @author ruoyi
 * @date 2025-12-08
 */
public interface VideoMapper 
{
    long countVideos(String douyinId);

    /**
     * "前六条"封顶专用的严格计数：按行数统计（不按 uid 去重），并忽略两侧空白。
     *
     * <p>countVideos 用 {@code count(distinct uid)}，一旦库里存在同一 uid 的多行，
     * 或 douyin_id 带了空格，算出来的"已入库条数"会偏小，封顶就形同虚设
     * （实测有账号一路涨到 18、25 条）。封顶判断宁可多算不可少算，所以单独开一个。</p>
     */
    long countVideosStrict(@Param("douyinId") String douyinId);
    /**
     * 查询video
     * 
     * @param id video主键
     * @return video
     */
    public Video selectVideoById(Long id);
    public Video selectVideoByUId(String uid);

    /**
     * 查询video列表
     * 
     * @param video video
     * @return video集合
     */
    public List<Video> selectVideoList(Video video);
    public List<Video> selectVideoList200(Video video);

    /**
     * 取某账号最近的若干条视频（AI 侧写用，避免把全部作品读入内存）。
     */
    public List<Video> selectRecentVideosByDouyin(@Param("douyinId") String douyinId,
                                                  @Param("limit") int limit);

    /**
     * 新增video
     * 
     * @param video video
     * @return 结果
     */
    public int insertVideo(Video video);

    /**
     * 修改video
     * 
     * @param video video
     * @return 结果
     */
    public int updateVideo(Video video);

    /**
     * 删除video
     * 
     * @param id video主键
     * @return 结果
     */
    public int deleteVideoById(Long id);

    /**
     * 批量删除video
     * 
     * @param ids 需要删除的数据主键集合
     * @return 结果
     */
    public int deleteVideoByIds(Long[] ids);
}
