package com.traceiq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Represents a single OpenTelemetry Span — the atomic unit of work in distributed tracing.
 *
 * ANALOGY: Think of a Swiggy food order as a "trace". Each span is one step:
 *   - Span 1: Customer places order (0ms - 50ms)
 *   - Span 2: Restaurant accepts (50ms - 200ms)
 *   - Span 3: Payment processing (200ms - 450ms)
 *   - Span 4: Delivery partner assigned (450ms - 500ms)
 *
 * The trace shows the full journey; each span shows one department's work.
 *
 * OpenTelemetry is the industry standard for distributed tracing (used at Google, Netflix, Flipkart).
 * By supporting OTel format, TraceIQ works with any modern microservices stack out of the box.
 *
 * WHY @JsonIgnoreProperties(ignoreUnknown = true)?
 *   Real OTel payloads have 40+ fields. We only care about ~10.
 *   Without this, Jackson would throw an exception on unknown fields and crash ingestion.
 *   This is defensive programming — never let unknown input break your system.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Span {

    /**
     * traceId — groups ALL spans from ONE request together.
     * e.g., "1a2b3c4d5e6f7890" — same for all 50 spans in a single checkout flow.
     * This is how we reconstruct "what happened during this one user request?"
     */
    @JsonProperty("traceId")
    private String traceId;

    /**
     * spanId — uniquely identifies THIS specific span within the trace.
     * Like an employee badge number — unique within the company (trace).
     */
    @JsonProperty("spanId")
    private String spanId;

    /**
     * parentSpanId — which span CALLED this span.
     * null = this is the root span (entry point, e.g., the API gateway).
     * Forms a tree structure when you link parent → children.
     */
    @JsonProperty("parentSpanId")
    private String parentSpanId;

    /**
     * operationName — human-readable name of the operation.
     * e.g., "POST /api/checkout", "DB.query:SELECT orders", "Redis.GET:cart"
     */
    @JsonProperty("operationName")
    private String operationName;

    /**
     * serviceName — which microservice produced this span.
     * e.g., "order-service", "payment-service", "notification-service"
     */
    @JsonProperty("serviceName")
    private String serviceName;

    /**
     * startTimeNanos — when this operation STARTED, in nanoseconds since epoch.
     * WHY nanoseconds? Distributed systems need high-precision timing to order events
     * correctly. Milliseconds can be too coarse — two spans can start in the same ms.
     */
    @JsonProperty("startTimeNanos")
    private long startTimeNanos;

    /**
     * durationNanos — how long this operation took, in nanoseconds.
     * durationNanos = endTime - startTime (stored as duration, not endTime, to save bandwidth)
     */
    @JsonProperty("durationNanos")
    private long durationNanos;

    /**
     * status — did this span succeed or fail?
     * Values: "OK", "ERROR", "UNSET"
     * Used in anomaly detection — ERROR spikes = incident signal
     */
    @JsonProperty("status")
    private String status;

    /**
     * attributes — arbitrary key-value metadata attached to this span.
     * e.g., {"http.method": "POST", "db.statement": "SELECT * FROM orders", "user.id": "u123"}
     * This is where the rich debugging context lives.
     */
    @JsonProperty("attributes")
    private Map<String, String> attributes = new HashMap<>();

    /**
     * receivedAt — when WE received this span (wall clock time).
     * Different from startTimeNanos because of network delay.
     * Used for watermark calculations (late-arriving span detection).
     */
    private Instant receivedAt;

    // ─── Constructors ───────────────────────────────────────────────────────

    public Span() {
        // Jackson needs a no-arg constructor for deserialization
        this.receivedAt = Instant.now();
    }

    public Span(String traceId, String spanId, String operationName,
                String serviceName, long startTimeNanos, long durationNanos) {
        this.traceId = traceId;
        this.spanId = spanId;
        this.operationName = operationName;
        this.serviceName = serviceName;
        this.startTimeNanos = startTimeNanos;
        this.durationNanos = durationNanos;
        this.status = "OK";
        this.receivedAt = Instant.now();
    }

    // ─── Computed helpers ──────────────────────────────────────────────────

    /**
     * Returns duration in milliseconds (more human-readable for display).
     * Interviewers love this: "why store nanos but expose millis?" 
     * Answer: Store with precision, expose with convenience.
     */
    public double getDurationMillis() {
        return durationNanos / 1_000_000.0;
    }

    /**
     * Is this span an error? Convenience method used in anomaly detection.
     */
    public boolean isError() {
        return "ERROR".equalsIgnoreCase(status);
    }

    /**
     * Is this span a "root" span (entry point of the trace)?
     */
    public boolean isRootSpan() {
        return parentSpanId == null || parentSpanId.isEmpty();
    }

    // ─── Getters & Setters ─────────────────────────────────────────────────

    public String getTraceId() { return traceId; }
    public void setTraceId(String traceId) { this.traceId = traceId; }

    public String getSpanId() { return spanId; }
    public void setSpanId(String spanId) { this.spanId = spanId; }

    public String getParentSpanId() { return parentSpanId; }
    public void setParentSpanId(String parentSpanId) { this.parentSpanId = parentSpanId; }

    public String getOperationName() { return operationName; }
    public void setOperationName(String operationName) { this.operationName = operationName; }

    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }

    public long getStartTimeNanos() { return startTimeNanos; }
    public void setStartTimeNanos(long startTimeNanos) { this.startTimeNanos = startTimeNanos; }

    public long getDurationNanos() { return durationNanos; }
    public void setDurationNanos(long durationNanos) { this.durationNanos = durationNanos; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Map<String, String> getAttributes() { return attributes; }
    public void setAttributes(Map<String, String> attributes) { this.attributes = attributes; }

    public Instant getReceivedAt() { return receivedAt; }
    public void setReceivedAt(Instant receivedAt) { this.receivedAt = receivedAt; }

    @Override
    public String toString() {
        return String.format("Span{traceId='%s', spanId='%s', op='%s', service='%s', duration=%.2fms, status='%s'}",
                traceId, spanId, operationName, serviceName, getDurationMillis(), status);
    }
}
