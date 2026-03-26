package com.traceiq.model;

import java.time.Instant;
import java.util.List;

/**
 * An Incident represents a detected anomaly that needs investigation.
 *
 * ANALOGY: In a call centre (like Paytm support), an "incident" is when the monitoring
 * system raises an alert: "Payment failure rate just jumped from 0.5% to 15%!"
 * The Incident captures: what happened, when, how severe, and which services are involved.
 *
 * Incidents are the OUTPUT of the anomaly detector (Phase 3) and the INPUT to:
 *   1. Pattern Engine (Phase 4) — find similar past incidents
 *   2. LLM Agent (Phase 5) — generate a runbook
 *
 * WHY a separate Incident class vs just using Trace?
 *   A Trace is raw data. An Incident is a DECISION — "this trace is abnormal enough
 *   to warrant investigation". Separation of concerns: don't mix raw ingestion with
 *   derived analysis results. Interviewers love this distinction.
 */
public class Incident {

    /** Unique ID for this incident (generated when anomaly is detected) */
    private final String incidentId;

    /** The trace that triggered this incident */
    private final String traceId;

    /** When this incident was detected */
    private final Instant detectedAt;

    /**
     * Severity level
     * LOW: Z-score 2-3 (slightly unusual)
     * MEDIUM: Z-score 3-4 (clearly abnormal)
     * HIGH: Z-score 4+ or error rate >10% (production impact likely)
     * CRITICAL: Z-score 6+ or error rate >30% (production is on fire)
     */
    private final Severity severity;

    /** Human-readable description of what anomaly was detected */
    private final String anomalyDescription;

    /** The Z-score value that triggered this incident */
    private final double zScore;

    /** Observed value (e.g., latency in ms, error rate as percentage) */
    private final double observedValue;

    /** Baseline (normal) value for comparison */
    private final double baselineValue;

    /** Services involved — tells the agent where to look */
    private final List<String> affectedServices;

    /** The AI-generated runbook (null until LLM agent processes this incident) */
    private String runbook;

    /** Similar past incidents found by Pattern Engine */
    private List<SimilarIncident> similarIncidents;

    /** Current status of this incident */
    private IncidentStatus status;

    // ─── Enum: Severity ─────────────────────────────────────────────────────

    public enum Severity {
        LOW, MEDIUM, HIGH, CRITICAL;

        /** Converts Z-score to severity level */
        public static Severity fromZScore(double zScore) {
            if (zScore >= 6.0) return CRITICAL;
            if (zScore >= 4.0) return HIGH;
            if (zScore >= 3.0) return MEDIUM;
            return LOW;
        }
    }

    // ─── Enum: IncidentStatus ────────────────────────────────────────────────

    public enum IncidentStatus {
        DETECTED,        // Just detected by anomaly engine
        INVESTIGATING,   // LLM agent is working on it
        RUNBOOK_READY,   // Runbook generated, waiting for human action
        RESOLVED,        // Engineer confirmed resolution
        FALSE_POSITIVE   // Turned out to be a deployment or expected traffic spike
    }

    // ─── Constructor ─────────────────────────────────────────────────────────

    public Incident(String incidentId, String traceId, Severity severity,
                    String anomalyDescription, double zScore,
                    double observedValue, double baselineValue,
                    List<String> affectedServices) {
        this.incidentId = incidentId;
        this.traceId = traceId;
        this.detectedAt = Instant.now();
        this.severity = severity;
        this.anomalyDescription = anomalyDescription;
        this.zScore = zScore;
        this.observedValue = observedValue;
        this.baselineValue = baselineValue;
        this.affectedServices = affectedServices;
        this.status = IncidentStatus.DETECTED;
    }

    // ─── Getters & Setters ───────────────────────────────────────────────────

    public String getIncidentId() { return incidentId; }
    public String getTraceId() { return traceId; }
    public Instant getDetectedAt() { return detectedAt; }
    public Severity getSeverity() { return severity; }
    public String getAnomalyDescription() { return anomalyDescription; }
    public double getZScore() { return zScore; }
    public double getObservedValue() { return observedValue; }
    public double getBaselineValue() { return baselineValue; }
    public List<String> getAffectedServices() { return affectedServices; }
    public String getRunbook() { return runbook; }
    public void setRunbook(String runbook) { this.runbook = runbook; }
    public List<SimilarIncident> getSimilarIncidents() { return similarIncidents; }
    public void setSimilarIncidents(List<SimilarIncident> similarIncidents) { this.similarIncidents = similarIncidents; }
    public IncidentStatus getStatus() { return status; }
    public void setStatus(IncidentStatus status) { this.status = status; }

    @Override
    public String toString() {
        return String.format("Incident{id='%s', severity=%s, zScore=%.2f, desc='%s', services=%s}",
                incidentId, severity, zScore, anomalyDescription, affectedServices);
    }
}
