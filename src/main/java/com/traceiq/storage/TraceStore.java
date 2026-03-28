package com.traceiq.storage;

import com.traceiq.model.Trace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory store for completed traces.
 *
 * Completed traces are stored here AFTER anomaly detection, so the LLM agent
 * can retrieve the raw trace data when building context for runbook generation.
 *
 * WHY store raw traces?
 * The LLM agent needs to tell the engineer: "The slow span was payment-service,
 * it took 4.8 seconds, and had attribute db.statement=SELECT * FROM orders WHERE..."
 * Without the raw trace, the agent only has the incident summary — not enough context.
 */
public class TraceStore {

    private static final Logger log = LoggerFactory.getLogger(TraceStore.class);

    private final ConcurrentHashMap<String, Trace> traces = new ConcurrentHashMap<>();
    private static final int MAX_TRACES = 50_000;

    public void save(Trace trace) {
        if (traces.size() >= MAX_TRACES) {
            log.warn("TraceStore at capacity. Old traces may be evicted in future versions.");
        }
        traces.put(trace.getTraceId(), trace);
    }

    public Optional<Trace> findById(String traceId) {
        return Optional.ofNullable(traces.get(traceId));
    }

    public int getCount() { return traces.size(); }
}
