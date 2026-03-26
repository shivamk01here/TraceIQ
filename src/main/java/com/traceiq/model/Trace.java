package com.traceiq.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * A Trace is the complete picture of ONE distributed request — all spans assembled together.
 *
 * ANALOGY: If a Span is a single Zomato delivery step (order placed, payment done, etc.),
 * then a Trace is the ENTIRE ORDER from "customer taps order" to "food delivered".
 *
 * WHY assemble spans into traces?
 *   Spans arrive individually over the network (the NIO server receives them one by one).
 *   To detect anomalies, we need to see the FULL picture — "this checkout trace took 5s
 *   because the payment service span took 4.8s". We can't detect that by looking at
 *   individual spans in isolation.
 *
 * This is the "trace assembly" problem — a classic stream processing challenge.
 */
public class Trace {

    /** Unique identifier shared by all spans in this trace */
    private final String traceId;

    /** All spans that belong to this trace, in arrival order */
    private final List<Span> spans = new ArrayList<>();

    /** When the first span for this trace arrived at TraceIQ */
    private final Instant createdAt;

    /** When the most recent span for this trace arrived (for watermark logic) */
    private Instant lastUpdatedAt;

    /** Is this trace complete? (Used by watermark-based assembly logic) */
    private boolean complete;

    public Trace(String traceId) {
        this.traceId = traceId;
        this.createdAt = Instant.now();
        this.lastUpdatedAt = Instant.now();
        this.complete = false;
    }

    /**
     * Adds a span to this trace.
     * Called by TraceAssembler when a new span arrives with this traceId.
     *
     * Thread safety note: TraceAssembler uses ConcurrentHashMap for the trace map,
     * but individual Trace objects are accessed under synchronization.
     */
    public synchronized void addSpan(Span span) {
        spans.add(span);
        this.lastUpdatedAt = Instant.now();
    }

    /**
     * Calculates total end-to-end latency of this trace.
     * = (latest span end time) - (earliest span start time)
     *
     * WHY this matters: Root cause of slowness might be a deep child span.
     * E.g., API gateway span: 10ms, DB span: 4900ms → trace total: 4910ms
     */
    public long getTotalDurationNanos() {
        if (spans.isEmpty()) return 0;

        long earliestStart = spans.stream()
                .mapToLong(Span::getStartTimeNanos)
                .min()
                .orElse(0);

        long latestEnd = spans.stream()
                .mapToLong(s -> s.getStartTimeNanos() + s.getDurationNanos())
                .max()
                .orElse(0);

        return Math.max(0, latestEnd - earliestStart);
    }

    /** Total duration in milliseconds (human-readable) */
    public double getTotalDurationMillis() {
        return getTotalDurationNanos() / 1_000_000.0;
    }

    /**
     * How many spans in this trace have status=ERROR?
     * High error count = incident signal for anomaly detector.
     */
    public long getErrorCount() {
        return spans.stream().filter(Span::isError).count();
    }

    /**
     * Which services participated in this trace?
     * e.g., ["api-gateway", "order-service", "payment-service", "notification-service"]
     * Used in runbook generation — tells LLM agent which services to investigate.
     */
    public List<String> getDistinctServices() {
        return spans.stream()
                .map(Span::getServiceName)
                .filter(s -> s != null && !s.isEmpty())
                .distinct()
                .sorted()
                .toList(); // Java 16+ .toList()
    }

    /**
     * Finds the SLOWEST span in the trace.
     * This is the likely bottleneck — the "critical path" in distributed systems terms.
     */
    public Optional<Span> getSlowestSpan() {
        return spans.stream()
                .max(Comparator.comparingLong(Span::getDurationNanos));
    }

    /**
     * Gets the root span (the entry point — usually the API gateway or load balancer).
     * Identified by having no parentSpanId.
     */
    public Optional<Span> getRootSpan() {
        return spans.stream()
                .filter(Span::isRootSpan)
                .findFirst();
    }

    /** Does this trace have any error spans? */
    public boolean hasErrors() {
        return getErrorCount() > 0;
    }

    // ─── Getters & Setters ──────────────────────────────────────────────────

    public String getTraceId() { return traceId; }
    public List<Span> getSpans() { return spans; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getLastUpdatedAt() { return lastUpdatedAt; }
    public boolean isComplete() { return complete; }
    public void setComplete(boolean complete) { this.complete = complete; }
    public int getSpanCount() { return spans.size(); }

    @Override
    public String toString() {
        return String.format("Trace{id='%s', spans=%d, duration=%.2fms, errors=%d, services=%s}",
                traceId, spans.size(), getTotalDurationMillis(), getErrorCount(), getDistinctServices());
    }
}
