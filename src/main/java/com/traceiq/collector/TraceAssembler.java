package com.traceiq.collector;

import com.traceiq.config.AppConfig;
import com.traceiq.model.Span;
import com.traceiq.model.Trace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Assembles individual Spans into complete Traces.
 *
 * THE PROBLEM THIS SOLVES — "The Late-Arriving Data Problem":
 *   Spans arrive over the network. Due to:
 *   - Different network paths
 *   - Different service processing speeds
 *   - Retry logic in upstream services
 *   ...spans from the SAME trace can arrive SECONDS APART, even OUT OF ORDER.
 *
 *   EXAMPLE: In a Flipkart checkout flow with 20 services:
 *   - span from api-gateway arrives at T+0ms
 *   - span from inventory-service arrives at T+5ms
 *   - span from notification-service arrives at T+850ms (slow!)
 *   - span from payment-service arrives at T+1200ms (retry happened!)
 *
 *   If you emit the "completed" trace at T+5ms, you MISS the payment span!
 *   That means your anomaly detector won't see the 1200ms payment latency.
 *
 * THE SOLUTION — Watermarks:
 *   Wait for a configurable time (default: 30s) after the LAST SPAN ARRIVED
 *   before declaring a trace "complete". If no new spans arrive in 30s,
 *   flush the trace to downstream processing.
 *
 *   This is THE canonical solution to late-arriving data in stream processing.
 *   Apache Flink, Apache Spark Streaming, Google Dataflow all use watermarks.
 *   Knowing this pattern = senior-level interview answer.
 *
 * THREAD SAFETY:
 *   - ConcurrentHashMap for trace storage (multiple NIO threads write spans concurrently)
 *   - ScheduledExecutorService for periodic eviction (separate thread)
 *   - Individual Trace objects use synchronized addSpan()
 */
public class TraceAssembler {

    private static final Logger log = LoggerFactory.getLogger(TraceAssembler.class);

    /**
     * In-flight traces — traceId → Trace being assembled.
     *
     * WHY ConcurrentHashMap vs synchronized HashMap?
     * ConcurrentHashMap uses segment-level locking (not one global lock).
     * With 100 NIO threads writing spans, a global lock = massive contention.
     * ConcurrentHashMap gives ~16x better throughput under concurrent access.
     * INTERVIEW ANSWER: "HashMap is not thread-safe. I used ConcurrentHashMap
     * because it provides thread-safe operations without a global lock."
     */
    private final ConcurrentHashMap<String, Trace> inFlightTraces = new ConcurrentHashMap<>();

    /**
     * Tracks the LAST UPDATE TIME for each trace.
     * The watermark eviction thread uses this to know "is this trace stale?"
     */
    private final ConcurrentHashMap<String, Instant> lastUpdateTime = new ConcurrentHashMap<>();

    /** How long to wait after last span before declaring trace complete (seconds) */
    private final int watermarkSeconds;

    /** Maximum traces to hold in memory (prevents OOM under load) */
    private final int maxTraceSize;

    /**
     * Callback invoked when a trace is COMPLETE and ready for downstream processing.
     * Uses Consumer functional interface — caller injects processing logic.
     * WHY Consumer? Decouples assembly from processing. The assembler doesn't need
     * to know what happens to complete traces (could go to anomaly detector, could
     * go to storage, could go to a queue). Clean dependency inversion.
     */
    private final Consumer<Trace> onTraceComplete;

    /** ScheduledExecutorService — runs watermark eviction on a timer */
    private final ScheduledExecutorService evictionScheduler;

    // ─── Metrics counters ─────────────────────────────────────────────────

    private volatile long totalSpansReceived = 0;
    private volatile long totalTracesCompleted = 0;
    private volatile long totalSpansRejected = 0;

    // ─── Constructor ─────────────────────────────────────────────────────

    public TraceAssembler(Consumer<Trace> onTraceComplete) {
        AppConfig config = AppConfig.getInstance();
        this.watermarkSeconds = config.getWatermarkSeconds();
        this.maxTraceSize = config.getMaxTraceStoreSize();
        this.onTraceComplete = onTraceComplete;

        // Start background eviction thread
        this.evictionScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "trace-eviction-thread");
            t.setDaemon(true); // daemon = doesn't prevent JVM shutdown
            return t;
        });

        // Run eviction check every (watermarkSeconds / 2) to avoid excessive delay
        long evictionInterval = Math.max(1, watermarkSeconds / 2);
        evictionScheduler.scheduleAtFixedRate(
                this::evictStaleTraces,
                evictionInterval,
                evictionInterval,
                TimeUnit.SECONDS
        );

        log.info("TraceAssembler started — watermark={}s, maxSize={}", watermarkSeconds, maxTraceSize);
    }

    /**
     * Main entry point — called for every span that arrives via TCP.
     *
     * Algorithm:
     * 1. Check if we have room (backpressure)
     * 2. Get or create the Trace for this span's traceId
     * 3. Add the span to the trace
     * 4. Update the watermark timestamp
     */
    public void ingest(Span span) {
        totalSpansReceived++;

        // Backpressure: if map is full, reject new traces (not new spans to existing traces)
        if (!inFlightTraces.containsKey(span.getTraceId()) && inFlightTraces.size() >= maxTraceSize) {
            log.warn("TraceAssembler at capacity ({} traces). Rejecting new trace: {}", 
                    maxTraceSize, span.getTraceId());
            totalSpansRejected++;
            return;
        }

        // computeIfAbsent is atomic — no race condition between "check if exists" and "create"
        // This is the idiomatic ConcurrentHashMap pattern for get-or-create
        Trace trace = inFlightTraces.computeIfAbsent(span.getTraceId(), Trace::new);

        // Add span to the trace (Trace.addSpan is synchronized for safety)
        trace.addSpan(span);

        // Update watermark — "this trace got a new span just now"
        lastUpdateTime.put(span.getTraceId(), Instant.now());

        log.debug("Ingested span {} → trace {} (trace now has {} spans)",
                span.getSpanId(), span.getTraceId(), trace.getSpanCount());
    }

    /**
     * Eviction logic — runs on a schedule.
     * Finds traces where no new spans have arrived in > watermarkSeconds,
     * marks them complete, and sends them to the callback.
     *
     * WHY run this periodically vs on every span?
     * "On every span" means checking ALL traces on every span arrival = O(n) per span.
     * Periodic background check = O(n) every K seconds. Much more efficient.
     */
    private void evictStaleTraces() {
        Instant cutoff = Instant.now().minusSeconds(watermarkSeconds);
        List<String> toEvict = new ArrayList<>();

        // Identify stale traces
        lastUpdateTime.forEach((traceId, lastUpdate) -> {
            if (lastUpdate.isBefore(cutoff)) {
                toEvict.add(traceId);
            }
        });

        // Evict them
        for (String traceId : toEvict) {
            Trace trace = inFlightTraces.remove(traceId);
            lastUpdateTime.remove(traceId);

            if (trace != null && !trace.getSpans().isEmpty()) {
                trace.setComplete(true);
                totalTracesCompleted++;
                log.info("Trace {} complete — {} spans, {:.2f}ms total",
                        traceId, trace.getSpanCount(), trace.getTotalDurationMillis());

                // Fire the callback — sends trace to anomaly detector
                try {
                    onTraceComplete.accept(trace);
                } catch (Exception e) {
                    log.error("Error processing complete trace {}: {}", traceId, e.getMessage(), e);
                }
            }
        }

        if (!toEvict.isEmpty()) {
            log.debug("Evicted {} stale traces, {} still in-flight", toEvict.size(), inFlightTraces.size());
        }
    }

    /**
     * Force-flush a specific trace (useful for testing or immediate processing).
     */
    public void forceFlush(String traceId) {
        Trace trace = inFlightTraces.remove(traceId);
        lastUpdateTime.remove(traceId);
        if (trace != null) {
            trace.setComplete(true);
            totalTracesCompleted++;
            onTraceComplete.accept(trace);
        }
    }

    /**
     * Graceful shutdown — flush all in-flight traces before stopping.
     * WHY graceful shutdown? When you SIGTERM a production server, you don't want
     * to lose 30 seconds of traces that were mid-assembly. Flush first, then stop.
     */
    public void shutdown() {
        log.info("TraceAssembler shutting down, flushing {} in-flight traces", inFlightTraces.size());
        evictionScheduler.shutdown();

        // Force-flush all remaining traces
        new ArrayList<>(inFlightTraces.keySet()).forEach(this::forceFlush);

        log.info("TraceAssembler shutdown complete. Stats: received={}, completed={}, rejected={}",
                totalSpansReceived, totalTracesCompleted, totalSpansRejected);
    }

    // ─── Getters ─────────────────────────────────────────────────────────

    public int getInFlightTraceCount() { return inFlightTraces.size(); }
    public long getTotalSpansReceived() { return totalSpansReceived; }
    public long getTotalTracesCompleted() { return totalTracesCompleted; }
}
