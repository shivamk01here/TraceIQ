package com.traceiq.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Centralized configuration management for TraceIQ.
 *
 * WHY a dedicated config class?
 * Imagine hardcoding "localhost:9090" in 15 different files. When you deploy to production
 * (port 9191), you hunt through 15 files. Config class = change ONE place. 
 * This is the "single source of truth" principle — fundamental in professional code.
 *
 * PATTERN: Singleton + Properties file
 * - Singleton: only ONE AppConfig instance exists (it's static final)
 * - Properties file: external config (traceiq.properties) overrides defaults
 *
 * INTERVIEW INSIGHT: Real apps use tools like Spring @ConfigurationProperties or
 * Typesafe Config (Lightbend). For a zero-dependency version, this pattern is clean.
 *
 * HOW TO USE:
 *   AppConfig config = AppConfig.getInstance();
 *   int port = config.getTcpPort(); // returns 9090
 */
public class AppConfig {

    private static final Logger log = LoggerFactory.getLogger(AppConfig.class);

    // ─── Singleton ──────────────────────────────────────────────────────────

    /** Eagerly initialized singleton — thread-safe, no lazy-init needed */
    private static final AppConfig INSTANCE = new AppConfig();

    public static AppConfig getInstance() {
        return INSTANCE;
    }

    // ─── Properties storage ─────────────────────────────────────────────────

    private final Properties props = new Properties();

    private AppConfig() {
        loadDefaults();
        loadFromFile();
        loadFromEnvironment();
        log.info("TraceIQ configuration loaded successfully");
    }

    /**
     * Step 1: Set sensible defaults — system works with ZERO config files.
     * This is called "convention over configuration" — Netflix Eureka, Spring Boot use this.
     */
    private void loadDefaults() {
        // TCP Server (Phase 2)
        props.setProperty("tcp.port", "9090");
        props.setProperty("tcp.backlog", "100");
        props.setProperty("tcp.buffer.size", "8192");  // 8KB per connection

        // Trace Assembly (Phase 2)
        props.setProperty("trace.assembly.watermark.seconds", "30");  // wait 30s for late spans
        props.setProperty("trace.assembly.max.size", "10000");         // max traces in memory

        // Anomaly Detection (Phase 3)
        props.setProperty("anomaly.zscore.threshold", "3.0");   // 3σ = 99.7% confidence
        props.setProperty("anomaly.window.size", "100");         // last 100 data points for baseline
        props.setProperty("anomaly.window.eviction.seconds", "60"); // evict stale windows every 60s
        props.setProperty("anomaly.min.samples", "10");           // need 10 samples before detecting

        // Pattern Engine (Phase 4)
        props.setProperty("pattern.similarity.threshold", "0.75"); // 75% similarity = "similar"
        props.setProperty("pattern.top.k", "3");                    // return top 3 similar incidents
        props.setProperty("pattern.vector.store.max", "1000");      // max past incidents to remember

        // LLM Agent (Phase 5)
        props.setProperty("llm.model", "gpt-4o-mini");
        props.setProperty("llm.max.tokens", "2000");
        props.setProperty("llm.temperature", "0.2");  // low temp = deterministic, factual output
        props.setProperty("llm.timeout.seconds", "30");
        props.setProperty("llm.enabled", "true");
        props.setProperty("llm.base.url", "https://api.openai.com/v1");

        // Thread Pools (Phase 6)
        props.setProperty("threadpool.io.size", "4");       // NIO event loop threads
        props.setProperty("threadpool.cpu.size", "8");      // CPU-intensive processing
        props.setProperty("threadpool.llm.size", "2");      // LLM calls (rate-limited anyway)
        props.setProperty("queue.capacity", "1000");         // backpressure queue size

        // Metrics (Phase 7)
        props.setProperty("metrics.port", "9091");
        props.setProperty("metrics.enabled", "true");
    }

    /**
     * Step 2: Try to load from traceiq.properties on classpath.
     * If not found, that's OK — defaults are fine for development.
     */
    private void loadFromFile() {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("traceiq.properties")) {
            if (is != null) {
                props.load(is);
                log.info("Loaded configuration from traceiq.properties");
            } else {
                log.debug("No traceiq.properties found, using defaults");
            }
        } catch (IOException e) {
            log.warn("Failed to load traceiq.properties: {}", e.getMessage());
        }
    }

    /**
     * Step 3: Environment variables override everything.
     * WHY? In Docker/Kubernetes, you inject secrets via ENV vars (e.g., OPENAI_API_KEY).
     * Hardcoding API keys in property files = security disaster.
     *
     * Convention: TRACEIQ_LLM_API_KEY → overrides llm.api.key
     * (dots replaced by underscores, prefixed with TRACEIQ_)
     */
    private void loadFromEnvironment() {
        // API key specifically — critical to not commit to version control
        String apiKey = System.getenv("OPENAI_API_KEY");
        if (apiKey != null && !apiKey.isEmpty()) {
            props.setProperty("llm.api.key", apiKey);
        }

        // Allow overriding port via env (useful for Docker)
        String tcpPort = System.getenv("TRACEIQ_TCP_PORT");
        if (tcpPort != null) props.setProperty("tcp.port", tcpPort);

        String metricsPort = System.getenv("TRACEIQ_METRICS_PORT");
        if (metricsPort != null) props.setProperty("metrics.port", metricsPort);
    }

    // ─── Typed getters — safer than raw getString ──────────────────────────

    public int getTcpPort() { return getInt("tcp.port"); }
    public int getTcpBacklog() { return getInt("tcp.backlog"); }
    public int getTcpBufferSize() { return getInt("tcp.buffer.size"); }

    public int getWatermarkSeconds() { return getInt("trace.assembly.watermark.seconds"); }
    public int getMaxTraceStoreSize() { return getInt("trace.assembly.max.size"); }

    public double getZScoreThreshold() { return getDouble("anomaly.zscore.threshold"); }
    public int getWindowSize() { return getInt("anomaly.window.size"); }
    public int getWindowEvictionSeconds() { return getInt("anomaly.window.eviction.seconds"); }
    public int getMinSamplesForDetection() { return getInt("anomaly.min.samples"); }

    public double getSimilarityThreshold() { return getDouble("pattern.similarity.threshold"); }
    public int getTopKSimilar() { return getInt("pattern.top.k"); }
    public int getVectorStoreMax() { return getInt("pattern.vector.store.max"); }

    public String getLlmModel() { return getString("llm.model"); }
    public int getLlmMaxTokens() { return getInt("llm.max.tokens"); }
    public double getLlmTemperature() { return getDouble("llm.temperature"); }
    public int getLlmTimeoutSeconds() { return getInt("llm.timeout.seconds"); }
    public boolean isLlmEnabled() { return getBoolean("llm.enabled"); }
    public String getLlmApiKey() { return getString("llm.api.key"); }
    public String getLlmBaseUrl() { return getString("llm.base.url"); }

    public int getIoThreadPoolSize() { return getInt("threadpool.io.size"); }
    public int getCpuThreadPoolSize() { return getInt("threadpool.cpu.size"); }
    public int getLlmThreadPoolSize() { return getInt("threadpool.llm.size"); }
    public int getQueueCapacity() { return getInt("queue.capacity"); }

    public int getMetricsPort() { return getInt("metrics.port"); }
    public boolean isMetricsEnabled() { return getBoolean("metrics.enabled"); }

    // ─── Private helpers ──────────────────────────────────────────────────

    private String getString(String key) {
        return props.getProperty(key, "");
    }

    private int getInt(String key) {
        try {
            return Integer.parseInt(props.getProperty(key, "0").trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid integer config for key '{}', using 0", key);
            return 0;
        }
    }

    private double getDouble(String key) {
        try {
            return Double.parseDouble(props.getProperty(key, "0.0").trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid double config for key '{}', using 0.0", key);
            return 0.0;
        }
    }

    private boolean getBoolean(String key) {
        return Boolean.parseBoolean(props.getProperty(key, "false").trim());
    }
}
