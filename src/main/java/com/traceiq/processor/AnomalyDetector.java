package com.traceiq.processor;

import com.traceiq.config.AppConfig;
import com.traceiq.model.AnomalyResult;
import com.traceiq.model.Incident;
import com.traceiq.model.Span;
import com.traceiq.model.Trace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Detects anomalies in traces using Z-score statistical analysis.
 *
 * WHAT IS Z-SCORE?
 * Z = (observed - mean) / standardDeviation
 *
 * It answers: "How unusual is this value RELATIVE TO normal?"
 * Z=0: exactly average
 * Z=2: 2 standard deviations above mean (unusual, ~2.3% probability)
 * Z=3: 3 standard deviations above mean (very unusual, ~0.13% probability)
 * Z=5: 5 standard deviations above mean (almost certainly an incident)
 *
 * ANALOGY: Swiggy delivery times.
 * Your usual delivery is 30 minutes ± 5 minutes.
 * One delivery takes 75 minutes.
 * Z = (75 - 30) / 5 = 9.0 → 9 standard deviations above normal → definitely an incident!
 *
 * WHY Z-SCORE over simple threshold?
 * Simple threshold: "alert if latency > 2000ms"
 * Problem: What if a slow API normally takes 1800ms? 2100ms isn't unusual for it.
 * But a fast API that normally takes 20ms hitting 200ms IS unusual.
 *
 * Z-score is ADAPTIVE — the threshold adapts to each service's normal behavior.
 * This is why Netflix, Google, and Datadog use Z-score based alerting.
 *
 * METRICS WE TRACK PER SERVICE:
 * 1. Latency (p95 approximation via mean)
 * 2. Error rate (percentage of error spans)
 * 3. Span count per trace (sudden 10x increase = traffic spike)
 */
public class AnomalyDetector {

    private static final Logger log = LoggerFactory.getLogger(AnomalyDetector.class);

    /**
     * One sliding window per (service, metric) pair.
     * Key format: "serviceName:metricName" → e.g., "payment-service:latency"
     *
     * ConcurrentHashMap: multiple threads can process different traces simultaneously.
     * Each window is accessed by ONE thread at a time (via synchronized in updateWindow).
     */
    private final ConcurrentHashMap<String, SlidingWindowBuffer> windows = new ConcurrentHashMap<>();

    private final double zScoreThreshold;
    private final int windowSize;
    private final int minSamples;

    /** Callback when an anomaly is detected — sends incident to Pattern Engine + Agent */
    private final Consumer<Incident> onIncidentDetected;

    public AnomalyDetector(Consumer<Incident> onIncidentDetected) {
        AppConfig config = AppConfig.getInstance();
        this.zScoreThreshold = config.getZScoreThreshold();
        this.windowSize = config.getWindowSize();
        this.minSamples = config.getMinSamplesForDetection();
        this.onIncidentDetected = onIncidentDetected;
    }

    /**
     * Main entry point — called for each complete trace from TraceAssembler.
     *
     * Extracts metrics from the trace, runs Z-score analysis, creates incidents
     * for anomalous results.
     */
    public void analyze(Trace trace) {
        log.debug("Analyzing trace: {}", trace.getTraceId());

        List<AnomalyResult> anomalies = new ArrayList<>();

        // Analyze latency per service
        for (String service : trace.getDistinctServices()) {
            analyzeServiceLatency(trace, service, anomalies);
        }

        // Analyze error rate for the whole trace
        analyzeErrorRate(trace, anomalies);

        // Create incidents for any detected anomalies
        for (AnomalyResult anomaly : anomalies) {
            Incident incident = createIncident(anomaly, trace);
            log.warn("🚨 ANOMALY DETECTED: {} | Incident: {}", anomaly.getSummary(), incident.getIncidentId());
            onIncidentDetected.accept(incident);
        }

        if (anomalies.isEmpty()) {
            log.debug("No anomalies in trace {} (healthy)", trace.getTraceId());
        }
    }

    /**
     * Analyzes latency for a specific service in this trace.
     * Uses the MAXIMUM span duration for that service (the worst-case latency).
     */
    private void analyzeServiceLatency(Trace trace, String service, List<AnomalyResult> anomalies) {
        // Find max latency for this service in this trace
        double maxLatencyMs = trace.getSpans().stream()
                .filter(s -> service.equals(s.getServiceName()))
                .mapToDouble(Span::getDurationMillis)
                .max()
                .orElse(0.0);

        String windowKey = service + ":latency";
        AnomalyResult result = checkAnomaly(windowKey, service, "latency", maxLatencyMs);

        if (result.isAnomaly()) {
            anomalies.add(result);
        }
    }

    /**
     * Analyzes error rate across the entire trace.
     * Error rate = (error spans / total spans) * 100
     */
    private void analyzeErrorRate(Trace trace, List<AnomalyResult> anomalies) {
        if (trace.getSpanCount() == 0) return;

        double errorRate = (double) trace.getErrorCount() / trace.getSpanCount() * 100.0;
        String primaryService = trace.getDistinctServices().isEmpty() ? "unknown" : trace.getDistinctServices().get(0);

        String windowKey = primaryService + ":error_rate";
        AnomalyResult result = checkAnomaly(windowKey, primaryService, "error_rate", errorRate);

        if (result.isAnomaly()) {
            anomalies.add(result);
        }
    }

    /**
     * Core Z-score calculation.
     *
     * Steps:
     * 1. Get or create the sliding window for this metric
     * 2. Add the new observation to the window
     * 3. Calculate Z-score: (observed - mean) / stddev
     * 4. If Z-score > threshold → anomaly!
     *
     * WHY synchronized on the window?
     * Multiple traces can be analyzed concurrently (CompletableFuture in thread pool).
     * Two threads could simultaneously try to update the "payment-service:latency" window.
     * Without synchronization, we'd have a race condition corrupting the window state.
     */
    private AnomalyResult checkAnomaly(String windowKey, String service, String metric, double value) {
        // computeIfAbsent is atomic — thread-safe get-or-create
        SlidingWindowBuffer window = windows.computeIfAbsent(windowKey,
                k -> new SlidingWindowBuffer(k, windowSize));

        // Synchronize on this specific window — not on the whole map
        // This allows DIFFERENT windows to be updated concurrently (fine-grained locking)
        synchronized (window) {
            window.add(value);

            // Need minimum samples before Z-score is meaningful
            if (!window.hasMinimumSamples(minSamples)) {
                return new AnomalyResult(metric, service, value,
                        window.getMean(), window.getStandardDeviation(),
                        0.0, false, zScoreThreshold);
            }

            double mean = window.getMean();
            double stddev = window.getStandardDeviation();

            // Avoid division by zero — if stddev is near zero, all values are identical = no anomaly
            if (stddev < 0.001) {
                return new AnomalyResult(metric, service, value, mean, stddev,
                        0.0, false, zScoreThreshold);
            }

            // THE Z-SCORE CALCULATION
            double zScore = (value - mean) / stddev;

            // Only alert on POSITIVE anomalies (higher than normal)
            // Negative z-score = unusually fast or low error rate = good news!
            boolean isAnomaly = zScore > zScoreThreshold;

            return new AnomalyResult(metric, service, value, mean, stddev,
                    zScore, isAnomaly, zScoreThreshold);
        }
    }

    /**
     * Creates an Incident from an AnomalyResult.
     * Maps statistical output to business-meaningful incident metadata.
     */
    private Incident createIncident(AnomalyResult anomaly, Trace trace) {
        String incidentId = "INC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();

        String description = buildAnomalyDescription(anomaly);
        Incident.Severity severity = Incident.Severity.fromZScore(anomaly.zScore());

        return new Incident(
                incidentId,
                trace.getTraceId(),
                severity,
                description,
                anomaly.zScore(),
                anomaly.observedValue(),
                anomaly.mean(),
                trace.getDistinctServices()
        );
    }

    private String buildAnomalyDescription(AnomalyResult anomaly) {
        return String.format(
            "%s anomaly in %s: observed=%.2f (baseline=%.2f, z-score=%.1f). " +
            "This is %.1f%% above normal.",
            anomaly.metricName(), anomaly.serviceName(),
            anomaly.observedValue(), anomaly.mean(), anomaly.zScore(),
            anomaly.getPercentAboveBaseline()
        );
    }

    /** Number of metric windows currently being tracked */
    public int getWindowCount() { return windows.size(); }

    /** Get a specific window for inspection (used in tests) */
    public SlidingWindowBuffer getWindow(String key) { return windows.get(key); }
}
