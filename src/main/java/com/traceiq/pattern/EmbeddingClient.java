package com.traceiq.pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceiq.collector.SpanParser;
import com.traceiq.config.AppConfig;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Client for OpenAI's Embeddings API.
 *
 * WHAT ARE EMBEDDINGS?
 * Text → float[1536] (a list of 1536 numbers)
 *
 * The magic: semantically SIMILAR texts produce mathematically CLOSE vectors.
 * "Payment service timeout" and "payment-service response took too long" 
 * will have embeddings with cosine similarity > 0.90.
 *
 * "Payment service timeout" and "Nginx config reload" will have similarity ~0.2.
 *
 * This lets us do "semantic search" — find incidents with similar MEANING,
 * not just similar keywords. This is what makes TraceIQ smart.
 *
 * ANALOGY: Google Translate maps words to a "meaning space". Embeddings map
 * entire sentences to a "meaning space". Nearby = similar meaning.
 *
 * API USED: text-embedding-3-small (OpenAI)
 * - 1536 dimensions
 * - ~$0.02 per 1M tokens (very cheap)
 * - State-of-the-art for semantic similarity tasks
 *
 * GRACEFUL DEGRADATION:
 * If the API is unavailable or the key is missing, returns Optional.empty().
 * The caller (PatternEngine) handles this by skipping similarity search.
 * The system DEGRADES gracefully — still detects anomalies and generates basic runbooks,
 * just without similar incident lookup. Production systems MUST handle dependency failures.
 */
public class EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingClient.class);

    private static final String EMBEDDINGS_ENDPOINT = "/embeddings";
    private static final String EMBEDDING_MODEL = "text-embedding-3-small";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient httpClient;
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final String apiKey;
    private final boolean enabled;

    public EmbeddingClient() {
        AppConfig config = AppConfig.getInstance();
        this.baseUrl = config.getLlmBaseUrl();
        this.apiKey = config.getLlmApiKey();
        this.enabled = config.isLlmEnabled() && !apiKey.isEmpty();

        // OkHttpClient is thread-safe — create once, share everywhere
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(config.getLlmTimeoutSeconds(), TimeUnit.SECONDS)
                .build();

        this.mapper = SpanParser.getMapper();

        if (!enabled) {
            log.warn("EmbeddingClient disabled (LLM_ENABLED=false or OPENAI_API_KEY not set). " +
                    "Similar incident search will be skipped.");
        }
    }

    /**
     * Converts text to an embedding vector.
     *
     * @param text The incident description to embed
     * @return Optional<float[]> — empty if API unavailable or key missing
     */
    public Optional<float[]> embed(String text) {
        if (!enabled) {
            log.debug("Embedding skipped — client disabled");
            return Optional.empty();
        }

        if (text == null || text.isBlank()) {
            return Optional.empty();
        }

        try {
            // Build request body
            ObjectNode requestBody = mapper.createObjectNode();
            requestBody.put("model", EMBEDDING_MODEL);
            requestBody.put("input", truncateText(text)); // API has token limit

            String requestJson = mapper.writeValueAsString(requestBody);

            Request request = new Request.Builder()
                    .url(baseUrl + EMBEDDINGS_ENDPOINT)
                    .addHeader("Authorization", "Bearer " + apiKey)
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(requestJson, JSON_MEDIA_TYPE))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    log.warn("Embeddings API error: {} {}", response.code(), response.message());
                    return Optional.empty();
                }

                String responseBody = response.body().string();
                return parseEmbedding(responseBody);
            }

        } catch (IOException e) {
            log.warn("Failed to get embedding (network error): {}", e.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            log.error("Unexpected error getting embedding: {}", e.getMessage(), e);
            return Optional.empty();
        }
    }

    /**
     * Parses the OpenAI embedding API response.
     *
     * Response format:
     * {
     *   "data": [{ "embedding": [0.123, -0.456, ...1536 numbers...] }]
     * }
     */
    private Optional<float[]> parseEmbedding(String responseJson) throws Exception {
        JsonNode root = mapper.readTree(responseJson);
        JsonNode embeddingArray = root.path("data").path(0).path("embedding");

        if (embeddingArray.isMissingNode() || !embeddingArray.isArray()) {
            log.warn("Unexpected embedding response format: {}", responseJson.substring(0, Math.min(200, responseJson.length())));
            return Optional.empty();
        }

        float[] embedding = new float[embeddingArray.size()];
        for (int i = 0; i < embeddingArray.size(); i++) {
            embedding[i] = (float) embeddingArray.get(i).asDouble();
        }

        log.debug("Got embedding: {} dimensions", embedding.length);
        return Optional.of(embedding);
    }

    /**
     * Truncates text to prevent exceeding the API's token limit.
     * text-embedding-3-small has an 8192 token limit (~32KB of text).
     * Incident descriptions are much shorter, but safety first.
     */
    private String truncateText(String text) {
        int maxChars = 6000; // Conservative limit (~1500 tokens)
        return text.length() > maxChars ? text.substring(0, maxChars) + "..." : text;
    }

    public boolean isEnabled() { return enabled; }
}
