package com.phone.module.service;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.phone.common.utils.StringUtils;
import com.phone.module.domain.AiModelConfig;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * OpenAI 兼容对话接口调用（DeepSeek / 通义 / 智谱 / 自建网关均可）。
 *
 * 只负责一次同步对话调用，不做重试，异常信息直接抛出给上层记录到侧写失败原因。
 *
 * @author phone
 * @date 2026-12-08
 */
@Service
public class AiChatService
{
    private static final Logger log = LoggerFactory.getLogger(AiChatService.class);

    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");

    private static final String SYSTEM_PROMPT =
        "你是一名资深的人物研判分析师，擅长基于公开社交数据做克制、可追溯的人物侧写。"
            + "只依据用户提供的数据推断，不得编造具体事实；数据不足时明确写“数据不足”，"
            + "推断性结论标注“（推测）”。全部使用简体中文，不使用表情符号。";

    @Autowired
    private OkHttpClient okHttpClient;

    /**
     * 调用对话接口，返回模型正文。
     */
    public String chat(AiModelConfig config, String systemPrompt, String userPrompt)
    {
        if (config == null)
        {
            throw new IllegalStateException("未配置可用的 AI 模型");
        }
        if (StringUtils.isBlank(config.getApiKey()))
        {
            throw new IllegalStateException("AI 配置缺少调用密钥");
        }
        String endpoint = endpoint(config.getBaseUrl());
        int timeout = config.getTimeoutSeconds() == null ? 90 : Math.max(15, config.getTimeoutSeconds());

        JSONArray messages = new JSONArray();
        messages.add(message("system", StringUtils.isBlank(systemPrompt) ? SYSTEM_PROMPT : systemPrompt));
        messages.add(message("user", userPrompt));

        JSONObject payload = new JSONObject();
        payload.put("model", config.getModel());
        payload.put("messages", messages);
        payload.put("temperature", config.getTemperature() == null ? 0.7D : config.getTemperature());
        payload.put("max_tokens", config.getMaxTokens() == null ? 1600 : config.getMaxTokens());
        payload.put("stream", false);

        OkHttpClient client = okHttpClient.newBuilder()
            .connectTimeout(Math.min(timeout, 30), TimeUnit.SECONDS)
            .readTimeout(timeout, TimeUnit.SECONDS)
            .writeTimeout(timeout, TimeUnit.SECONDS)
            .build();

        Request request = new Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer " + config.getApiKey().trim())
            .addHeader("Content-Type", "application/json")
            .post(RequestBody.create(payload.toJSONString(), JSON_TYPE))
            .build();

        log.info("调用 AI 接口: {} model={}", endpoint, config.getModel());
        try (Response response = client.newCall(request).execute())
        {
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string();
            if (!response.isSuccessful())
            {
                throw new IllegalStateException("AI 接口返回 " + response.code() + "：" + errorMessage(text));
            }
            JSONObject json = JSON.parseObject(text);
            if (json == null)
            {
                throw new IllegalStateException("AI 接口返回内容无法解析");
            }
            JSONArray choices = json.getJSONArray("choices");
            if (choices == null || choices.isEmpty())
            {
                throw new IllegalStateException("AI 接口未返回生成结果：" + abbreviate(text, 200));
            }
            JSONObject message = choices.getJSONObject(0).getJSONObject("message");
            String content = message == null ? null : message.getString("content");
            if (StringUtils.isBlank(content))
            {
                throw new IllegalStateException("AI 返回内容为空");
            }
            return content.trim();
        }
        catch (IOException e)
        {
            throw new IllegalStateException("AI 接口连接失败：" + e.getMessage(), e);
        }
    }

    /**
     * 连通性测试：发一条极短对话，返回模型回复。
     */
    public String test(AiModelConfig config)
    {
        return chat(config, "你是接口连通性检查助手，只需一句话确认收到。", "请回复：连接正常");
    }

    private JSONObject message(String role, String content)
    {
        JSONObject item = new JSONObject();
        item.put("role", role);
        item.put("content", content);
        return item;
    }

    private String endpoint(String baseUrl)
    {
        String base = StringUtils.isBlank(baseUrl) ? "https://api.deepseek.com" : baseUrl.trim();
        while (base.endsWith("/"))
        {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith("/chat/completions"))
        {
            return base;
        }
        return base + "/chat/completions";
    }

    private String errorMessage(String text)
    {
        try
        {
            JSONObject json = JSON.parseObject(text);
            if (json != null)
            {
                JSONObject error = json.getJSONObject("error");
                if (error != null && StringUtils.isNotBlank(error.getString("message")))
                {
                    return error.getString("message");
                }
                if (StringUtils.isNotBlank(json.getString("message")))
                {
                    return json.getString("message");
                }
            }
        }
        catch (Exception ignored)
        {
            // 非 JSON 响应按原文截断展示
        }
        return abbreviate(text, 300);
    }

    private String abbreviate(String text, int max)
    {
        if (text == null)
        {
            return "";
        }
        String value = text.trim();
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }
}
