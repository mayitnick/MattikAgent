package org.vaylorm.mattikagent.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Распарсенный ответ от LLM по спецификации OpenAI Chat Completion API.
 */
public class LLMResponse {

    private final String content;
    private final String reasoningContent;
    private final List<ToolCall> toolCalls;
    private final JsonObject rawMessage;
    private final long promptTokens;
    private final long completionTokens;
    private final long totalTokens;
    private final long cachedTokens;
    private final boolean textToolMode;
    private final String finishReason;

    public record ToolCall(String id, String name, String argumentsJson) {}

    public LLMResponse(String content, List<ToolCall> toolCalls, JsonObject rawMessage) {
        this(content, "", toolCalls, rawMessage, 0, 0, 0, 0, false, "stop");
    }

    public LLMResponse(String content, List<ToolCall> toolCalls, JsonObject rawMessage, long promptTokens, long completionTokens, long totalTokens) {
        this(content, "", toolCalls, rawMessage, promptTokens, completionTokens, totalTokens, 0, false, "stop");
    }

    public LLMResponse(String content, List<ToolCall> toolCalls, JsonObject rawMessage, long promptTokens, long completionTokens, long totalTokens, long cachedTokens, boolean textToolMode) {
        this(content, "", toolCalls, rawMessage, promptTokens, completionTokens, totalTokens, cachedTokens, textToolMode, "stop");
    }

    public LLMResponse(String content, List<ToolCall> toolCalls, JsonObject rawMessage, long promptTokens, long completionTokens, long totalTokens, long cachedTokens, boolean textToolMode, String finishReason) {
        this(content, "", toolCalls, rawMessage, promptTokens, completionTokens, totalTokens, cachedTokens, textToolMode, finishReason);
    }

    public LLMResponse(String content, String reasoningContent, List<ToolCall> toolCalls, JsonObject rawMessage, long promptTokens, long completionTokens, long totalTokens, long cachedTokens, boolean textToolMode, String finishReason) {
        this.content = content != null ? content : "";
        this.reasoningContent = reasoningContent != null ? reasoningContent : "";
        this.toolCalls = toolCalls != null ? toolCalls : new ArrayList<>();
        this.rawMessage = rawMessage != null ? rawMessage : new JsonObject();
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.totalTokens = totalTokens > 0 ? totalTokens : (promptTokens + completionTokens);
        this.cachedTokens = cachedTokens;
        this.textToolMode = textToolMode;
        this.finishReason = finishReason != null ? finishReason : "stop";
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }

    public boolean isTextToolMode() {
        return textToolMode;
    }

    public String getContent() {
        return content;
    }

    public String getReasoningContent() {
        return reasoningContent;
    }

    public boolean hasReasoning() {
        return !reasoningContent.isBlank();
    }

    public String getFinishReason() {
        return finishReason;
    }

    public List<ToolCall> getToolCalls() {
        return toolCalls;
    }

    public JsonObject getRawMessage() {
        return rawMessage;
    }

    public long getPromptTokens() {
        return promptTokens;
    }

    public long getCompletionTokens() {
        return completionTokens;
    }

    public long getTotalTokens() {
        return totalTokens;
    }

    public long getCachedTokens() {
        return cachedTokens;
    }

    public static LLMResponse fromJson(JsonObject responseJson) {
        return fromJson(responseJson, false);
    }

    public static LLMResponse fromJson(JsonObject responseJson, boolean textToolMode) {
        if (responseJson == null) {
            return new LLMResponse("", List.of(), new JsonObject(), 0, 0, 0, 0, textToolMode, "error");
        }

        if (responseJson.has("error")) {
            JsonObject err = responseJson.getAsJsonObject("error");
            String errMsg = err.has("message") ? err.get("message").getAsString() : err.toString();
            String errCode = err.has("code") ? " [" + err.get("code").getAsString() + "]" : "";
            throw new RuntimeException("API Error" + errCode + ": " + errMsg);
        }

        if (!responseJson.has("choices") || responseJson.getAsJsonArray("choices").isEmpty()) {
            return new LLMResponse("", List.of(), new JsonObject(), 0, 0, 0, 0, textToolMode, "empty");
        }

        JsonObject choice = responseJson.getAsJsonArray("choices").get(0).getAsJsonObject();
        JsonObject message = choice.has("message") ? choice.getAsJsonObject("message") : new JsonObject();
        String finishReason = choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()
                ? choice.get("finish_reason").getAsString()
                : "stop";

        String content = message.has("content") && !message.get("content").isJsonNull()
                ? message.get("content").getAsString()
                : "";

        String reasoning = "";
        if (message.has("reasoning_content") && !message.get("reasoning_content").isJsonNull()) {
            reasoning = message.get("reasoning_content").getAsString();
        } else if (message.has("thought") && !message.get("thought").isJsonNull()) {
            reasoning = message.get("thought").getAsString();
        }

        List<ToolCall> calls = new ArrayList<>();
        if (message.has("tool_calls") && message.get("tool_calls").isJsonArray()) {
            JsonArray toolCallsArr = message.getAsJsonArray("tool_calls");
            for (int i = 0; i < toolCallsArr.size(); i++) {
                JsonObject tc = toolCallsArr.get(i).getAsJsonObject();
                String id = tc.has("id") ? tc.get("id").getAsString() : "call_" + i;
                JsonObject fn = tc.has("function") ? tc.getAsJsonObject("function") : new JsonObject();
                String name = fn.has("name") ? fn.get("name").getAsString() : "";
                String args = fn.has("arguments") ? fn.get("arguments").getAsString() : "{}";
                calls.add(new ToolCall(id, name, args));
            }
        }

        long promptTokens = 0;
        long completionTokens = 0;
        long totalTokens = 0;
        long cachedTokens = 0;

        if (responseJson.has("usage") && responseJson.get("usage").isJsonObject()) {
            JsonObject usage = responseJson.getAsJsonObject("usage");
            if (usage.has("prompt_tokens")) promptTokens = usage.get("prompt_tokens").getAsLong();
            if (usage.has("completion_tokens")) completionTokens = usage.get("completion_tokens").getAsLong();
            if (usage.has("total_tokens")) totalTokens = usage.get("total_tokens").getAsLong();

            // Извлечение информации о Prompt Caching
            if (usage.has("prompt_tokens_details") && usage.get("prompt_tokens_details").isJsonObject()) {
                JsonObject details = usage.getAsJsonObject("prompt_tokens_details");
                if (details.has("cached_tokens")) cachedTokens = details.get("cached_tokens").getAsLong();
            } else if (usage.has("cached_tokens")) {
                cachedTokens = usage.get("cached_tokens").getAsLong();
            } else if (usage.has("cached_content_token_count")) {
                cachedTokens = usage.get("cached_content_token_count").getAsLong();
            }
        }

        return new LLMResponse(content, reasoning, calls, message, promptTokens, completionTokens, totalTokens, cachedTokens, textToolMode, finishReason);
    }
}
