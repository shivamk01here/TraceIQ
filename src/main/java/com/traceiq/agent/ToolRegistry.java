package com.traceiq.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceiq.collector.SpanParser;
import com.traceiq.model.Incident;
import com.traceiq.model.Trace;
import com.traceiq.storage.IncidentStore;
import com.traceiq.storage.TraceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Tool Registry — implements the "tools" that the LLM agent can call.
 *
 * WHAT IS TOOL CALLING?
 * Modern LLMs (GPT-4o, Claude, Gemini) can "call functions" — instead of just
 * generating text, they generate: "I want to call function get_logs with args {...}"
 * Your code executes the function, returns the result, and the LLM continues.
 *
 * ANALOGY: Imagine a detective who can say "I need to check the CCTV footage from
 * that camera" — and an assistant actually goes to get it. The LLM is the detective,
 * your ToolRegistry is the assistant, and the tools are the data sources.
 *
 * WHY is this powerful for incident response?
 * Instead of asking "summarize this incident", you ask the LLM to INVESTIGATE:
 * 1. LLM: "Let me check the logs" → calls get_logs(service, timeRange)
 * 2. Tool returns: "ERROR: DB connection pool exhausted"
 * 3. LLM: "Let me check recent deployments" → calls get_deployments(service)
 * 4. Tool returns: "Deployed v2.3.1 at 14:30 UTC"
 * 5. LLM: "Let me check DB metrics" → calls get_db_metrics()
 * 6. Tool returns: "Connection pool at 98% utilization"
 * 7. LLM synthesizes: "Root cause: v2.3.1 introduced a connection leak. Roll back."
 *
 * This is "agentic" AI — the LLM makes DECISIONS about what to investigate.
 *
 * THESE ARE MOCK TOOLS for the portfolio project.
 * In a real integration, they'd call:
 * - get_logs → Elasticsearch/Splunk/Loki API
 * - get_deployments → Kubernetes/ArgoCD/Jenkins API
 * - get_db_metrics → Prometheus/Datadog API
 */
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private final TraceStore traceStore;
    private final IncidentStore incidentStore;

    public ToolRegistry(TraceStore traceStore, IncidentStore incidentStore) {
        this.traceStore = traceStore;
        this.incidentStore = incidentStore;
    }

    /**
     * Returns the tool definitions in OpenAI function calling format.
     * This is what we send in the system/tools parameter of the API call.
     *
     * Format: List of tool definition objects with name, description, parameters schema.
     * The LLM uses the DESCRIPTION to decide which tool to call.
     * The PARAMETERS schema tells it what args to provide.
     */
    public List<Map<String, Object>> getToolDefinitions() {
        return List.of(
            buildTool("get_logs",
                "Retrieves recent log entries for a specific service. " +
                "Use this to understand what errors or warnings occurred around the incident time.",
                Map.of(
                    "service_name", Map.of("type", "string", "description", "Name of the microservice"),
                    "time_range_minutes", Map.of("type", "integer", "description", "How many minutes back to look (default: 15)"),
                    "log_level", Map.of("type", "string", "description", "Filter by level: ERROR, WARN, INFO")
                ),
                List.of("service_name")
            ),

            buildTool("get_recent_deployments",
                "Retrieves recent deployment history for a service. " +
                "Use this to check if a recent code change caused the incident.",
                Map.of(
                    "service_name", Map.of("type", "string", "description", "Name of the microservice"),
                    "hours_back", Map.of("type", "integer", "description", "How many hours back to check (default: 24)")
                ),
                List.of("service_name")
            ),

            buildTool("get_db_metrics",
                "Retrieves database performance metrics: connection pool usage, query times, lock waits. " +
                "Use this when database-related spans are slow.",
                Map.of(
                    "db_name", Map.of("type", "string", "description", "Database identifier"),
                    "time_range_minutes", Map.of("type", "integer", "description", "Time range in minutes (default: 15)")
                ),
                List.of("db_name")
            ),

            buildTool("get_trace_details",
                "Retrieves the full span details for a specific trace. " +
                "Use this to see exactly which spans were slow or errored.",
                Map.of(
                    "trace_id", Map.of("type", "string", "description", "The trace ID from the incident")
                ),
                List.of("trace_id")
            )
        );
    }

    /**
     * Executes a tool by name with the given arguments.
     * Returns the tool result as a JSON string (sent back to the LLM).
     */
    public String executeTool(String toolName, Map<String, Object> args) {
        log.info("Executing tool: {} with args: {}", toolName, args);

        return switch (toolName) {
            case "get_logs" -> executGetLogs(args);
            case "get_recent_deployments" -> executeGetDeployments(args);
            case "get_db_metrics" -> executeGetDbMetrics(args);
            case "get_trace_details" -> executeGetTraceDetails(args);
            default -> "{\"error\": \"Unknown tool: " + toolName + "\"}";
        };
    }

    // ─── Tool implementations (mock data for demo) ─────────────────────────

    private String executGetLogs(Map<String, Object> args) {
        String service = (String) args.getOrDefault("service_name", "unknown");
        int minutes = (int) args.getOrDefault("time_range_minutes", 15);
        String level = (String) args.getOrDefault("log_level", "ERROR");

        // Mock logs — in production, call Elasticsearch/Loki API
        Instant now = Instant.now();
        List<Map<String, String>> logs = new ArrayList<>();

        // Simulate realistic log entries based on service name patterns
        if (service.contains("payment") || service.contains("db") || service.contains("database")) {
            logs.add(logEntry(now.minus(2, ChronoUnit.MINUTES), "ERROR", service,
                    "Connection pool timeout: waiting for connection exceeded 30s. Pool size: 50/50 active."));
            logs.add(logEntry(now.minus(5, ChronoUnit.MINUTES), "WARN", service,
                    "Connection pool utilization at 87%"));
            logs.add(logEntry(now.minus(8, ChronoUnit.MINUTES), "ERROR", service,
                    "Query timeout: SELECT * FROM orders WHERE status='pending' exceeded 10s"));
        } else if (service.contains("cache") || service.contains("redis")) {
            logs.add(logEntry(now.minus(1, ChronoUnit.MINUTES), "ERROR", service,
                    "Redis connection refused: connect ECONNREFUSED 10.0.1.45:6379"));
            logs.add(logEntry(now.minus(3, ChronoUnit.MINUTES), "WARN", service,
                    "Cache hit rate dropped to 23% (normal: 89%)"));
        } else {
            logs.add(logEntry(now.minus(3, ChronoUnit.MINUTES), "ERROR", service,
                    "Upstream dependency timeout after 5000ms"));
            logs.add(logEntry(now.minus(7, ChronoUnit.MINUTES), "WARN", service,
                    "High latency detected: P99 = 4200ms (SLA: 500ms)"));
        }

        return toJson(Map.of("service", service, "time_range_minutes", minutes,
                "log_level_filter", level, "entries", logs, "total_errors_in_range", logs.size()));
    }

    private String executeGetDeployments(Map<String, Object> args) {
        String service = (String) args.getOrDefault("service_name", "unknown");
        int hoursBack = (int) args.getOrDefault("hours_back", 24);

        Instant now = Instant.now();
        List<Map<String, Object>> deployments = new ArrayList<>();

        // Simulate a recent deployment that might have caused the issue
        deployments.add(Map.of(
            "version", "v2.3.1",
            "deployed_at", now.minus(45, ChronoUnit.MINUTES).toString(),
            "deployed_by", "ci-pipeline",
            "commit", "a1b2c3d",
            "commit_message", "feat: increase connection pool size for peak traffic",
            "status", "SUCCESS",
            "rollback_version", "v2.3.0"
        ));
        deployments.add(Map.of(
            "version", "v2.3.0",
            "deployed_at", now.minus(2, ChronoUnit.DAYS).minus(3, ChronoUnit.HOURS).toString(),
            "deployed_by", "ci-pipeline",
            "status", "SUCCESS",
            "rollback_version", "v2.2.9"
        ));

        return toJson(Map.of(
            "service", service,
            "hours_back", hoursBack,
            "deployments", deployments,
            "note", "Latest deployment was 45 minutes ago — correlates with incident start time"
        ));
    }

    private String executeGetDbMetrics(Map<String, Object> args) {
        String db = (String) args.getOrDefault("db_name", "primary");
        int minutes = (int) args.getOrDefault("time_range_minutes", 15);

        return toJson(Map.of(
            "database", db,
            "time_range_minutes", minutes,
            "metrics", Map.of(
                "connection_pool_utilization_pct", 98,
                "active_connections", 498,
                "max_connections", 500,
                "avg_query_time_ms", 2340,
                "slow_queries_count", 47,
                "lock_wait_time_ms", 890,
                "deadlocks_last_5min", 3
            ),
            "top_slow_queries", List.of(
                "SELECT * FROM orders WHERE status='pending' — avg 4200ms (47 executions)",
                "UPDATE inventory SET quantity=? WHERE sku=? — avg 1800ms (89 executions)"
            ),
            "alert", "Connection pool near capacity. 3 deadlocks in last 5 minutes."
        ));
    }

    private String executeGetTraceDetails(Map<String, Object> args) {
        String traceId = (String) args.getOrDefault("trace_id", "");

        Optional<Trace> traceOpt = traceStore.findById(traceId);
        if (traceOpt.isEmpty()) {
            return "{\"error\": \"Trace not found: " + traceId + "\"}";
        }

        Trace trace = traceOpt.get();
        List<Map<String, Object>> spanDetails = new ArrayList<>();

        for (var span : trace.getSpans()) {
            spanDetails.add(Map.of(
                "spanId", span.getSpanId(),
                "operation", span.getOperationName(),
                "service", span.getServiceName(),
                "durationMs", span.getDurationMillis(),
                "status", span.getStatus(),
                "attributes", span.getAttributes()
            ));
        }

        return toJson(Map.of(
            "traceId", traceId,
            "totalDurationMs", trace.getTotalDurationMillis(),
            "spanCount", trace.getSpanCount(),
            "errorCount", trace.getErrorCount(),
            "services", trace.getDistinctServices(),
            "spans", spanDetails
        ));
    }

    // ─── Helpers ─────────────────────────────────────────────────────────

    private Map<String, String> logEntry(Instant time, String level, String service, String message) {
        return Map.of("timestamp", time.toString(), "level", level,
                "service", service, "message", message);
    }

    private String toJson(Object obj) {
        try {
            return SpanParser.getMapper().writeValueAsString(obj);
        } catch (Exception e) {
            return "{\"error\": \"serialization failed\"}";
        }
    }

    private Map<String, Object> buildTool(String name, String description,
                                          Map<String, Object> properties,
                                          List<String> required) {
        return Map.of(
            "type", "function",
            "function", Map.of(
                "name", name,
                "description", description,
                "parameters", Map.of(
                    "type", "object",
                    "properties", properties,
                    "required", required
                )
            )
        );
    }
}
