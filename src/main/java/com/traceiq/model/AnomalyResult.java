package com.traceiq.model;

/**
 * The raw output from the anomaly detection engine for a single metric observation.
 *
 * Think of this as the "verdict" from the statistical analysis:
 * "This latency reading of 2500ms is 4.7 standard deviations above normal — ANOMALOUS."
 *
 * WHY a separate result class?
 * The detector produces MANY results (one per metric per window).
 * Most are NOT anomalies. The Incident is only created for the anomalous ones.
 * Separation of concerns: detection logic vs incident management logic.
 */
public record AnomalyResult(
        /** The metric being measured: "latency", "error_rate", "throughput" */
        String metricName,

        /** The service this metric belongs to */
        String serviceName,

        /** The value we just observed */
        double observedValue,

        /** The statistical baseline (mean of the sliding window) */
        double mean,

        /** Standard deviation of the sliding window */
        double standardDeviation,

        /** How many standard deviations away from mean. Key signal. */
        double zScore,

        /** Is this considered anomalous? (zScore > threshold) */
        boolean isAnomaly,

        /** Z-score threshold used for this detection */
        double threshold
) {
    /** 
     * How much ABOVE baseline is the observed value?
     * e.g., 150% means "50% worse than normal"
     */
    public double getPercentAboveBaseline() {
        if (mean == 0) return 0;
        return ((observedValue - mean) / mean) * 100;
    }

    public String getSummary() {
        return String.format("[%s/%s] observed=%.2f, baseline=%.2f, z=%.2f, anomaly=%s",
                serviceName, metricName, observedValue, mean, zScore, isAnomaly);
    }
}
