package com.traceiq.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceiq.collector.SpanParser;
import com.traceiq.config.AppConfig;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Low-level HTTP client for the OpenAI Chat Completions API with tool calling.
 *
 * WHAT THIS CLASS DOES:
 * Sends messages + tool definitions to OpenAI, receives either:
 * (a) A text response — the LLM's final answer
 * (b) A tool call request — "I want to call function X with args Y"
 *
 * The LLMAgent class handles the LOOP (call LLM → execute tool → call LLM again).
 * This class handles only the SINGLE HTTP REQUEST/RESPONSE cycle.
 * Again: single responsibility principle.
 *
 * REQUEST FORMAT (OpenAI Chat Completions API):
 * {
 *   "model": "gpt-4o-mini",
 *   "messages": [...conversation history...],
 *   "tools": [...tool definitions...],
 *   "tool_choice": "auto"   ← let LLM decide when to use tools
 * }
 *
 * RESPONSE FORMAT — two cases:
 * Case 1 (text response): finish_reason = "stop"
 *   → choices[0].message.content = "Here is the runbook..."
 *
 * Case 2 (tool call): finish_reason = "tool_calls"
 *   → choices[0].message.tool_calls[0].function.name = "get_logs"
 *   → choices[0].message.tool_calls[0].function.arguments = '{"service_name":"payment-service"}'
 */
public class LLMClient {

    private static final Logger log = LoggerFactory.getLogger(LLMClient.class);

    private static final String CHAT_ENDPOINT = "/chat/completions";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient httpClient;
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int maxTokens;
    private final double temperature;
    private final boolean enabled;

    public LLMClient() {
        AppConfig config = AppConfig.getInstance();
        this.baseUrl = config.getLlmBaseUrl();
        this.apiKey = config.getLlmApiKey();
        this.model = config.getLlmModel();
        this.maxTokens = config.getLlmMaxTokens();
        this.temperature = config.getLlmTemperature();
        this.enabled = config.isLlmEnabled() && !apiKey.isEmpty();

        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(config.getLlmTimeoutSeconds(), TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build();

        this.mapper = SpanParser.getMapper();

        if (!enabled) {
            log.warn("LLMClient disabled. Set OPENAI_API_KEY env var to enable AI runbook generation.");
        }
    }

    /**
     * Sends a chat completion request and returns the response.
     *
     * @param messages The conversation history (system + user + assistant turns)
     * @param tools    Tool definitions (null = no tools, just generate text)
     * @return LLMResponse containing either text or tool call request
     */
    public Optional<LLMResponse> chat(List<Map<String, Object>> messages,
                                       List<Map<String, Object>> tools) {
        if (!enabled) {
            return Optional.empty();
        }

        try {
            String requestJson = buildRequestJson(messages, tools);

            Request request = new Request.Builder()
                    .url(baseUrl + CHAT_ENDPOINT)
                    .addHeader("Authorization", "Bearer " + apiKey)
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(requestJson, JSON_MEDIA_TYPE))
                    .build();

            log.debug("Calling LLM API: model={}, messages={}", model, messages.size());

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String body = response.body() != null ? response.body().string() : "no body";
                    log.warn("LLM API error: {} {} — {}", response.code(), response.message(), body);
                    return Optional.empty();
                }

                String responseBody = response.body().string();
                return parseResponse(responseBody);
            }

        } catch (IOException e) {
            log.warn("LLM API network error: {}", e.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            log.error("Unexpected LLM error: {}", e.getMessage(), e);
            return Optional.empty();
        }
    }

    private String buildRequestJson(List<Map<String, Object>> messages,
                                     List<Map<String, Object>> tools) throws Exception {
        ObjectNode root = mapper.createObjectNode();
        root.put("model", model);
        root.put("max_tokens", maxTokens);
        root.put("temperature", temperature);

        // Messages array
        ArrayNode messagesNode = root.putArray("messages");
        for (Map<String, Object> msg : messages) {
            messagesNode.add(mapper.convertValue(msg, ObjectNode.class));
        }

        // Tools array (optional)
        if (tools != null && !tools.isEmpty()) {
            ArrayNode toolsNode = root.putArray("tools");
            for (Map<String, Object> tool : tools) {
                toolsNode.add(mapper.convertValue(tool, ObjectNode.class));
            }
            root.put("tool_choice", "auto");
        }

        return mapper.writeValueAsString(root);
    }

    private Optional<LLMResponse> parseResponse(String responseJson) throws Exception {
        JsonNode root = mapper.readTree(responseJson);
        JsonNode choice = root.path("choices").path(0);

        if (choice.isMissingNode()) {
            log.warn("No choices in LLM response");
            return Optional.empty();
        }

        String finishReason = choice.path("finish_reason").asText();
        JsonNode message = choice.path("message");

        if ("tool_calls".equals(finishReason)) {
            // LLM wants to call a tool
            JsonNode toolCallNode = message.path("tool_calls").path(0);
            String toolCallId = toolCallNode.path("id").asText();
            String toolName = toolCallNode.path("function").path("name").asText();
            String argsJson = toolCallNode.path("function").path("arguments").asText();

            Map<String, Object> args = mapper.readValue(argsJson, Map.class);

            log.info("LLM requested tool call: {}({}) [id={}]", toolName, args, toolCallId);

            // Also capture the assistant message with tool_calls (needed for conversation history)
            String assistantMessageJson = mapper.writeValueAsString(message);

            return Optional.of(LLMResponse.toolCall(toolCallId, toolName, args, assistantMessageJson));

        } else {
            // LLM generated text response
            String content = message.path("content").asText();
            int promptTokens = root.path("usage").path("prompt_tokens").asInt(0);
            int completionTokens = root.path("usage").path("completion_tokens").asInt(0);

            log.debug("LLM text response: {} chars, tokens used: {}+{}",
                    content.length(), promptTokens, completionTokens);

            return Optional.of(LLMResponse.text(content));
        }
    }

    public boolean isEnabled() { return enabled; }

    // ─── Response wrapper ─────────────────────────────────────────────────

    /**
     * Sealed class representing LLM response — either text or a tool call request.
     *
     * WHY sealed + permits?
     * We know EXACTLY two response types exist. Sealed prevents anyone adding
     * a third subclass elsewhere. Pattern matching in switch (Java 17+) works cleanly:
     *   switch (response) {
     *     case LLMResponse.Text t -> ...
     *     case LLMResponse.ToolCall tc -> ...
     *   }
     */
    public sealed interface LLMResponse permits LLMResponse.Text, LLMResponse.ToolCall {

        record Text(String content) implements LLMResponse {}

        record ToolCall(String toolCallId, String toolName,
                        Map<String, Object> arguments,
                        String rawAssistantMessage) implements LLMResponse {}

        static LLMResponse text(String content) { return new Text(content); }

        static LLMResponse toolCall(String id, String name, Map<String, Object> args, String raw) {
            return new ToolCall(id, name, args, raw);
        }

        default boolean isText() { return this instanceof Text; }
        default boolean isToolCall() { return this instanceof ToolCall; }
    }
}
