package com.traceiq.processor;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * A fixed-size sliding window over a stream of numeric values.
 *
 * ANALOGY: Your Paytm UPI app shows "average transaction amount this week".
 * That's a sliding window — always the LAST 7 days, moving forward in time.
 * Old values "slide out", new values "slide in".
 *
 * WHY sliding window for anomaly detection?
 * Alternative: Use ALL historical data. Problem: after 3 months, "baseline" is stale.
 * If your service was slow last month but fast now, the old data pollutes the baseline.
 * Sliding window = "what's NORMAL right now, based on RECENT data"
 *
 * DATA STRUCTURE CHOICE — ArrayDeque vs ArrayList vs LinkedList:
 * - We need O(1) add-to-end and O(1) remove-from-front (oldest expires)
 * - ArrayDeque: O(1) for both operations, no node overhead
 * - ArrayList: O(n) for remove-from-front (shifts all elements)
 * - LinkedList: O(1) but extra memory per node (next/prev pointers)
 * ArrayDeque wins for a fixed-size FIFO window. This is the textbook answer.
 *
 * THREAD SAFETY: This class is NOT thread-safe by itself.
 * Synchronization is handled by AnomalyDetector which owns these windows.
 * Single-responsibility: buffer manages data, caller manages concurrency.
 */
public class SlidingWindowBuffer {

    /** The window data — recent observations, oldest first */
    private final Deque<Double> values;

    /** Maximum number of observations to keep */
    private final int maxSize;

    /** Running sum — maintained incrementally to avoid O(n) sum on each insert */
    private double runningSum = 0.0;

    /** Name of the metric this window tracks (for logging) */
    private final String metricKey;

    public SlidingWindowBuffer(String metricKey, int maxSize) {
        this.metricKey = metricKey;
        this.maxSize = maxSize;
        this.values = new ArrayDeque<>(maxSize); // initial capacity = maxSize avoids resizing
    }

    /**
     * Adds a new observation to the window.
     * If window is full, evicts the oldest observation.
     *
     * WHY maintain runningSum incrementally?
     * Alternative: values.stream().mapToDouble().sum() on every insert.
     * For window size 1000, that's 1000 additions per insert = O(n).
     * Maintaining runningSum = O(1) per insert. HUGE difference at scale.
     */
    public void add(double value) {
        if (values.size() >= maxSize) {
            // Remove oldest (head of deque)
            double evicted = values.removeFirst();
            runningSum -= evicted; // O(1) update
        }

        values.addLast(value);
        runningSum += value; // O(1) update
    }

    /**
     * Calculate the mean (average) of the current window.
     * WHY not cache this? Mean changes on every add() — caching would be stale.
     * But with O(1) runningSum, computing mean is O(1) anyway. No need to cache.
     */
    public double getMean() {
        if (values.isEmpty()) return 0.0;
        return runningSum / values.size();
    }

    /**
     * Calculate the standard deviation of the current window.
     *
     * WHY standard deviation?
     * It measures how SPREAD OUT the values are from the mean.
     * Low σ: values are tightly clustered (predictable)
     * High σ: values are widely spread (variable)
     *
     * Formula: σ = sqrt( Σ(xi - μ)² / n )
     *
     * WHY O(n) here but O(1) for mean?
     * Standard deviation requires two passes: first compute mean, then compute deviations.
     * Can be done in one pass with Welford's online algorithm (used in production systems
     * like Prometheus). This is an optimization opportunity — great interview conversation.
     */
    public double getStandardDeviation() {
        if (values.size() < 2) return 0.0;

        double mean = getMean();
        double sumSquaredDeviations = 0.0;

        for (double v : values) {
            double deviation = v - mean;
            sumSquaredDeviations += deviation * deviation;
        }

        return Math.sqrt(sumSquaredDeviations / values.size());
    }

    /** Returns current number of observations in the window */
    public int size() { return values.size(); }

    /** Is the window at full capacity? (Has enough data for meaningful statistics) */
    public boolean isFull() { return values.size() >= maxSize; }

    /** Has the minimum number of samples for detection? */
    public boolean hasMinimumSamples(int minSamples) { return values.size() >= minSamples; }

    /** Most recent value added */
    public double getLatest() {
        return values.isEmpty() ? 0.0 : values.peekLast();
    }

    public String getMetricKey() { return metricKey; }
    public int getMaxSize() { return maxSize; }

    @Override
    public String toString() {
        return String.format("SlidingWindow{key='%s', size=%d/%d, mean=%.2f, σ=%.2f}",
                metricKey, values.size(), maxSize, getMean(), getStandardDeviation());
    }
}
