package com.phone.module.service.impl;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.phone.common.utils.DateUtils;
import com.phone.common.utils.StringUtils;
import com.phone.module.domain.Account;
import com.phone.module.domain.AccountContent;
import com.phone.module.domain.AiModelConfig;
import com.phone.module.domain.AiPersonaProfile;
import com.phone.module.domain.Comment;
import com.phone.module.domain.Video;
import com.phone.module.mapper.AccountContentMapper;
import com.phone.module.mapper.AccountMapper;
import com.phone.module.mapper.AiPersonaProfileMapper;
import com.phone.module.mapper.CommentMapper;
import com.phone.module.mapper.VideoMapper;
import com.phone.module.service.AiChatService;
import com.phone.module.service.IAiModelConfigService;
import com.phone.module.service.IAiPersonaService;

/**
 * 人员 AI 侧写Service业务层处理
 *
 * 聚合已采集到的账号资料、作品、评论区人员与自己留下的评论，交给当前启用的模型生成侧写，
 * 结果按抖音号唯一保存。数据不足时由模型自行说明，不在这里补造任何内容。
 *
 * @author phone
 * @date 2026-12-08
 */
@Service
public class AiPersonaServiceImpl implements IAiPersonaService
{
    private static final Logger log = LoggerFactory.getLogger(AiPersonaServiceImpl.class);

    private static final String STATUS_PROCESSING = "0";
    private static final String STATUS_DONE = "1";
    private static final String STATUS_FAILED = "2";

    /** 同一个人连续点击时，3 分钟内不重复提交 */
    private static final long PROCESSING_GUARD_MILLIS = 3 * 60 * 1000L;

    private static final int MAX_VIDEOS = 10;
    private static final int MAX_COMMENTS_PER_VIDEO = 3;
    private static final int MAX_RELATED_ACCOUNTS = 20;
    private static final int MAX_OWN_COMMENTS = 30;
    private static final int MAX_PROMPT_CHARS = 14000;

    private static final String PERSONA_SYSTEM_PROMPT =
        "你是一名资深的人物研判分析师，负责根据抖音公开数据输出人物侧写。要求：\n"
            + "1. 只依据给定数据下结论，数据没覆盖的部分写“数据不足”，禁止编造具体经历、职业、住址或联系方式。\n"
            + "2. 推断性结论必须在句末标注“（推测）”，并尽量给出所依据的数据。\n"
            + "3. 输出简体中文，不使用表情符号、不使用表格和 Markdown 标题符号，按下面的编号分段输出：\n"
            + "一、人物画像概要（3 到 5 句总体判断）\n"
            + "二、基础信息与身份推断（性别、年龄段、所在地区、教育或职业线索）\n"
            + "三、兴趣与内容偏好（题材、消费与生活方式线索）\n"
            + "四、性格与表达风格（语气、情绪倾向、互动方式）\n"
            + "五、社交关系与影响力（粉丝规模、评论人群特征、互动强度）\n"
            + "六、风险与异常点（内容合规、账号真实性、数据矛盾等）\n"
            + "七、可用标签（不超过 10 个，用中文逗号分隔）\n"
            + "每段控制在 120 字以内，结论要克制、可核查。";

    @Autowired
    private AiPersonaProfileMapper personaMapper;

    @Autowired
    private IAiModelConfigService aiModelConfigService;

    @Autowired
    private AiChatService aiChatService;

    @Autowired
    private AccountMapper accountMapper;

    @Autowired
    private VideoMapper videoMapper;

    @Autowired
    private AccountContentMapper accountContentMapper;

    @Autowired
    private CommentMapper commentMapper;

    @Override
    public AiPersonaProfile selectByDouyinId(String douyinId)
    {
        if (StringUtils.isBlank(douyinId))
        {
            return null;
        }
        return personaMapper.selectByDouyinId(douyinId.trim());
    }

    @Override
    public Map<String, String> selectStatusMap(List<String> douyinIds)
    {
        Map<String, String> result = new HashMap<>();
        if (douyinIds == null || douyinIds.isEmpty())
        {
            return result;
        }
        List<String> ids = new ArrayList<>();
        for (String id : douyinIds)
        {
            if (StringUtils.isNotBlank(id))
            {
                ids.add(id.trim());
            }
        }
        if (ids.isEmpty())
        {
            return result;
        }
        List<AiPersonaProfile> rows = personaMapper.selectStatusByDouyinIds(ids);
        if (rows != null)
        {
            for (AiPersonaProfile row : rows)
            {
                result.put(row.getDouyinId(), row.getStatus());
            }
        }
        return result;
    }

    @Override
    public boolean prepareGenerate(String douyinId)
    {
        String id = douyinId == null ? "" : douyinId.trim();
        if (StringUtils.isBlank(id))
        {
            throw new IllegalArgumentException("抖音号不能为空");
        }
        AiPersonaProfile exist = personaMapper.selectByDouyinId(id);
        if (exist != null && STATUS_PROCESSING.equals(exist.getStatus()))
        {
            Date updated = exist.getUpdateTime();
            if (updated != null
                && System.currentTimeMillis() - updated.getTime() < PROCESSING_GUARD_MILLIS)
            {
                return false;
            }
        }
        Date now = DateUtils.getNowDate();
        if (exist == null)
        {
            AiPersonaProfile profile = new AiPersonaProfile();
            profile.setDouyinId(id);
            profile.setStatus(STATUS_PROCESSING);
            profile.setCreateTime(now);
            profile.setUpdateTime(now);
            personaMapper.insertAiPersonaProfile(profile);
        }
        else
        {
            AiPersonaProfile update = new AiPersonaProfile();
            update.setDouyinId(id);
            update.setStatus(STATUS_PROCESSING);
            update.setErrorMsg("");
            personaMapper.updateAiPersonaProfile(update);
        }
        return true;
    }

    @Async
    @Override
    public void runGenerate(String douyinId)
    {
        String id = douyinId == null ? "" : douyinId.trim();
        AiPersonaProfile update = new AiPersonaProfile();
        update.setDouyinId(id);
        AiModelConfig config = null;
        try
        {
            config = aiModelConfigService.selectEnabledConfig();
            if (config == null)
            {
                throw new IllegalStateException("请先在 AI 配置中启用一个模型");
            }
            String prompt = buildUserPrompt(id);
            if (StringUtils.isBlank(prompt))
            {
                throw new IllegalStateException("该账号还没有已采集的资料，无法侧写");
            }
            String content = aiChatService.chat(config, PERSONA_SYSTEM_PROMPT, prompt);
            update.setStatus(STATUS_DONE);
            update.setContent(content);
            update.setModel(config.getModel());
            update.setErrorMsg("");
            log.info("人员侧写完成: {} model={}", id, config.getModel());
        }
        catch (Exception e)
        {
            String message = StringUtils.isBlank(e.getMessage()) ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("人员侧写失败: {} 原因: {}", id, message);
            update.setStatus(STATUS_FAILED);
            update.setErrorMsg(abbreviate(message, 900));
            update.setModel(config == null ? null : config.getModel());
        }
        personaMapper.updateAiPersonaProfile(update);
    }

    @Override
    public void deleteByDouyinId(String douyinId)
    {
        if (StringUtils.isNotBlank(douyinId))
        {
            personaMapper.deleteByDouyinId(douyinId.trim());
        }
    }

    // =====================================================
    // 数据汇总
    // =====================================================
    private String buildUserPrompt(String douyinId)
    {
        StringBuilder prompt = new StringBuilder();
        prompt.append("请根据以下抖音公开数据，对抖音号 ").append(douyinId).append(" 的账号主体做人物侧写。\n");
        prompt.append("数据来自采集系统，可能不完整；未采集到的维度请直接说明数据不足。\n\n");

        Account account = accountMapper.selectByDouyinId(douyinId);
        JSONObject profile = parseObject(account == null ? null : account.getJsonString());
        boolean hasProfile = profile != null && !profile.isEmpty();
        prompt.append("【账号基础资料】\n");
        if (hasProfile)
        {
            appendLine(prompt, "昵称", firstValue(profile, "nickname", "nick_name"));
            appendLine(prompt, "性别", firstValue(profile, "gender"));
            appendLine(prompt, "年龄", firstValue(profile, "age"));
            appendLine(prompt, "地区", firstValue(profile, "region", "ip_location", "city"));
            appendLine(prompt, "学校", firstValue(profile, "school"));
            appendLine(prompt, "个人简介", firstValue(profile, "signature", "profile_text", "bio", "desc"));
            appendLine(prompt, "实名信息", firstValue(profile, "real_name", "real_name_info"));
            appendLine(prompt, "粉丝数", firstValue(profile, "fans_count", "follower_count"));
            appendLine(prompt, "关注数", firstValue(profile, "follow_count", "following_count"));
            appendLine(prompt, "获赞数", firstValue(profile, "likes_count", "like_count"));
            appendLine(prompt, "作品总数", firstValue(profile, "works_count", "video_count"));
        }
        else
        {
            prompt.append("未采集到账号主页资料。\n");
        }
        prompt.append("\n");

        List<Video> videos = loadVideos(douyinId);
        prompt.append("【作品与评论区】已采集作品 ").append(videos.size()).append(" 条");
        if (videos.size() > MAX_VIDEOS)
        {
            prompt.append("，以下展示互动量最高的 ").append(MAX_VIDEOS).append(" 条");
        }
        prompt.append("\n");
        int index = 1;
        for (Video video : videos)
        {
            if (index > MAX_VIDEOS)
            {
                break;
            }
            JSONObject stat = parseObject(video.getJsonString());
            JSONArray comments = parseArray(video.getContent());
            prompt.append(index).append(". 点赞 ").append(valueOf(stat, "likes")).append(" · 收藏 ")
                .append(valueOf(stat, "collects")).append(" · 分享 ").append(valueOf(stat, "shares"))
                .append(" · 已采集评论 ").append(comments == null ? 0 : comments.size()).append(" 条");
            if (comments != null)
            {
                List<String> texts = new ArrayList<>();
                for (int i = 0; i < comments.size() && texts.size() < MAX_COMMENTS_PER_VIDEO; i++)
                {
                    JSONObject comment = comments.getJSONObject(i);
                    if (comment == null)
                    {
                        continue;
                    }
                    String text = comment.getString("text");
                    if (StringUtils.isBlank(text))
                    {
                        text = comment.getString("content");
                    }
                    if (StringUtils.isNotBlank(text))
                    {
                        texts.add("“" + abbreviate(text.trim(), 60) + "”");
                    }
                }
                if (!texts.isEmpty())
                {
                    prompt.append("；代表评论：").append(String.join("、", texts));
                }
            }
            prompt.append("\n");
            index++;
        }
        if (videos.isEmpty())
        {
            prompt.append("未采集到作品数据。\n");
        }
        prompt.append("\n");

        List<AccountContent> related = loadRelatedAccounts(douyinId);
        prompt.append("【评论区与关系采集到的人员】共 ").append(related.size()).append(" 人");
        if (related.size() > MAX_RELATED_ACCOUNTS)
        {
            prompt.append("，以下展示互动最多的 ").append(MAX_RELATED_ACCOUNTS).append(" 人");
        }
        prompt.append("\n");
        int relatedIndex = 1;
        for (AccountContent item : related)
        {
            if (relatedIndex > MAX_RELATED_ACCOUNTS)
            {
                break;
            }
            JSONObject info = parseObject(item.getJsonString());
            String nickname = firstValue(info, "nickname");
            String gender = firstValue(info, "gender");
            String age = firstValue(info, "age");
            String region = firstValue(info, "region", "ip_location");
            String signature = firstValue(info, "signature", "profile_text", "bio");
            StringBuilder line = new StringBuilder("- ");
            line.append(StringUtils.isBlank(nickname) ? "未实名用户" : nickname);
            List<String> attrs = new ArrayList<>();
            if (StringUtils.isNotBlank(gender))
            {
                attrs.add(gender);
            }
            if (StringUtils.isNotBlank(age))
            {
                attrs.add(StringUtils.isNotBlank(gender) ? age.replace(gender, "") : age);
            }
            if (StringUtils.isNotBlank(region))
            {
                attrs.add(region);
            }
            if (item.getCount() != null && item.getCount() > 0)
            {
                attrs.add("记录 " + item.getCount() + " 次");
            }
            if (!attrs.isEmpty())
            {
                line.append("（").append(String.join("，", attrs)).append("）");
            }
            if (StringUtils.isNotBlank(signature))
            {
                line.append("：").append(abbreviate(signature.trim(), 40));
            }
            prompt.append(line).append("\n");
            relatedIndex++;
        }
        if (related.isEmpty())
        {
            prompt.append("未采集到评论区人员。\n");
        }
        prompt.append("\n");

        List<Comment> ownComments = loadOwnComments(douyinId);
        if (!ownComments.isEmpty())
        {
            prompt.append("【本人留下的评论】共 ").append(ownComments.size()).append(" 条\n");
            int count = 0;
            for (Comment comment : ownComments)
            {
                if (count >= MAX_OWN_COMMENTS)
                {
                    break;
                }
                if (StringUtils.isNotBlank(comment.getCommentText()))
                {
                    prompt.append("- “").append(abbreviate(comment.getCommentText().trim(), 60)).append("”\n");
                    count++;
                }
            }
            prompt.append("\n");
        }
        prompt.append("【输出要求】严格按系统提示的七段结构输出；没有数据支撑的维度写数据不足，不要补造。");

        String text = prompt.toString();
        if (text.length() > MAX_PROMPT_CHARS)
        {
            text = text.substring(0, MAX_PROMPT_CHARS) + "\n（数据过长，已截断）";
        }
        return text;
    }

    private List<Video> loadVideos(String douyinId)
    {
        List<Video> videos = videoMapper.selectRecentVideosByDouyin(douyinId, 100);
        if (videos == null)
        {
            return new ArrayList<>();
        }
        videos.sort((left, right) -> Long.compare(likesOf(right), likesOf(left)));
        return videos;
    }

    private long likesOf(Video video)
    {
        JSONObject stat = parseObject(video.getJsonString());
        return toNumber(valueOf(stat, "likes"));
    }

    private List<AccountContent> loadRelatedAccounts(String douyinId)
    {
        List<AccountContent> rows = accountContentMapper.selectTopAccountsByName(douyinId, 40);
        return rows == null ? new ArrayList<>() : rows;
    }

    private List<Comment> loadOwnComments(String douyinId)
    {
        List<Comment> rows = commentMapper.selectRecentCommentsByUser(douyinId, 60);
        return rows == null ? new ArrayList<>() : rows;
    }

    // =====================================================
    // 小工具
    // =====================================================
    private void appendLine(StringBuilder builder, String label, String value)
    {
        if (StringUtils.isNotBlank(value))
        {
            builder.append(label).append("：").append(value.trim()).append("\n");
        }
    }

    private String firstValue(JSONObject object, String... keys)
    {
        if (object == null)
        {
            return null;
        }
        for (String key : keys)
        {
            String value = object.getString(key);
            if (StringUtils.isNotBlank(value) && !"null".equalsIgnoreCase(value.trim()))
            {
                return value;
            }
        }
        return null;
    }

    private String valueOf(JSONObject object, String key)
    {
        String value = firstValue(object, key);
        return StringUtils.isBlank(value) ? "未知" : value;
    }

    private JSONObject parseObject(String json)
    {
        if (StringUtils.isBlank(json))
        {
            return new JSONObject(true);
        }
        try
        {
            JSONObject object = JSON.parseObject(json);
            return object == null ? new JSONObject(true) : object;
        }
        catch (Exception ignored)
        {
            return new JSONObject(true);
        }
    }

    private JSONArray parseArray(String json)
    {
        if (StringUtils.isBlank(json))
        {
            return new JSONArray();
        }
        try
        {
            JSONArray array = JSON.parseArray(json);
            return array == null ? new JSONArray() : array;
        }
        catch (Exception ignored)
        {
            return new JSONArray();
        }
    }

    private long toNumber(String value)
    {
        if (StringUtils.isBlank(value))
        {
            return 0L;
        }
        String text = value.trim().replace(",", "");
        double multiplier = 1D;
        if (text.endsWith("万") || text.endsWith("w") || text.endsWith("W"))
        {
            multiplier = 10000D;
            text = text.substring(0, text.length() - 1);
        }
        else if (text.endsWith("亿"))
        {
            multiplier = 100000000D;
            text = text.substring(0, text.length() - 1);
        }
        try
        {
            return (long) (Double.parseDouble(text) * multiplier);
        }
        catch (NumberFormatException ignored)
        {
            return 0L;
        }
    }

    private String abbreviate(String text, int max)
    {
        if (text == null)
        {
            return "";
        }
        String value = text.trim().replaceAll("\\s+", " ");
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }
}
