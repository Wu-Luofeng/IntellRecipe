package com.springboot.intellrecipe.recipe.client;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import javax.annotation.Resource;

@Slf4j
@Component
public class DeepSeekClient {

    @Value("${deepseek.api-key}")
    private String apiKey;

    @Value("${deepseek.model:deepseek-chat}")
    private String model;

    @Value("${deepseek.base-url:https://api.deepseek.com}")
    private String baseUrl;

    @Resource
    private RestTemplate restTemplate;

    public String chat(String messages, String tools) {
        String url = baseUrl + "/chat/completions";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);

        JSONObject body = new JSONObject();
        body.set("model", model);
        body.set("messages", JSONUtil.parseArray(messages));
        if (tools != null && !tools.isEmpty()) {
            body.set("tools", JSONUtil.parseArray(tools));
        }

        HttpEntity<String> entity = new HttpEntity<>(body.toString(), headers);

        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return response.getBody();
        } catch (Exception e) {
            log.error("DeepSeek API call failed", e);
            throw new RuntimeException("DeepSeek API call failed: " + e.getMessage());
        }
    }

    /** 是否配置了可用的 key（占位符视为未配置） */
    public boolean isConfigured() {
        if (apiKey == null) return false;
        String k = apiKey.trim();
        return !k.isEmpty() && !k.contains("your-api-key") && !k.equals("placeholder") && k.startsWith("sk-");
    }

    /**
     * 纯对话调用（非工具模式）：用于"一餐食谱规划"这类一次性 JSON 生成。
     *
     * @param jsonMode true 时启用 response_format=json_object，要求模型只输出 JSON
     */
    public String chatRaw(String systemPrompt, String userPrompt, double temperature, int maxTokens, boolean jsonMode) {
        String url = baseUrl + "/chat/completions";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);

        cn.hutool.json.JSONArray messages = new cn.hutool.json.JSONArray();
        cn.hutool.json.JSONObject sys = new cn.hutool.json.JSONObject();
        sys.set("role", "system");
        sys.set("content", systemPrompt);
        messages.set(sys);
        cn.hutool.json.JSONObject usr = new cn.hutool.json.JSONObject();
        usr.set("role", "user");
        usr.set("content", userPrompt);
        messages.set(usr);

        JSONObject body = new JSONObject();
        body.set("model", model);
        body.set("messages", messages);
        body.set("temperature", temperature);
        body.set("max_tokens", maxTokens);
        if (jsonMode) {
            JSONObject rf = new JSONObject();
            rf.set("type", "json_object");
            body.set("response_format", rf);
        }
        HttpEntity<String> entity = new HttpEntity<String>(body.toString(), headers);
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
        return response.getBody();
    }

    public JSONObject extractAssistantMessage(String response) {
        JSONObject json = JSONUtil.parseObj(response);
        JSONArray choices = json.getJSONArray("choices");
        if (choices == null || choices.isEmpty()) {
            throw new RuntimeException("DeepSeek returned empty choices");
        }
        return choices.getJSONObject(0).getJSONObject("message");
    }

    public boolean hasToolCalls(JSONObject message) {
        JSONArray toolCalls = message.getJSONArray("tool_calls");
        return toolCalls != null && !toolCalls.isEmpty();
    }
}