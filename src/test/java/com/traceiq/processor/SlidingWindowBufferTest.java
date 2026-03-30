package com.traceiq.processor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("SlidingWindowBuffer Tests")
class SlidingWindowBufferTest {

    @Test
    @DisplayName("Mean is correct after adding values")
    void meanCalculation() {
        SlidingWindowBuffer window = new SlidingWindowBuffer("test:latency", 10);
        window.add(100.0);
        window.add(200.0);
        window.add(300.0);

        assertEquals(200.0, window.getMean(), 0.001);
    }

    @Test
    @DisplayName("Oldest value is evicted when window is full")
    void evictsOldestValue() {
        SlidingWindowBuffer window = new SlidingWindowBuffer("test", 3);
        window.add(100.0);
        window.add(200.0);
        window.add(300.0);
        // Window is now full: [100, 200, 300], mean=200

        window.add(400.0);
        // 100 should be evicted: [200, 300, 400], mean=300

        assertEquals(3, window.size());
        assertEquals(300.0, window.getMean(), 0.001);
    }

    @Test
    @DisplayName("Standard deviation is 0 for identical values")
    void stddevZeroForIdenticalValues() {
        SlidingWindowBuffer window = new SlidingWindowBuffer("test", 10);
        window.add(500.0);
        window.add(500.0);
        window.add(500.0);

        assertEquals(0.0, window.getStandardDeviation(), 0.001);
    }

    @Test
    @DisplayName("Standard deviation is correct for known data set")
    void stddevCalculation() {
        // Values: [2, 4, 4, 4, 5, 5, 7, 9] — textbook example
        // Mean = 5.0, Variance = 4.0, StdDev = 2.0
        SlidingWindowBuffer window = new SlidingWindowBuffer("test", 10);
        for (double v : new double[]{2, 4, 4, 4, 5, 5, 7, 9}) {
            window.add(v);
        }

        assertEquals(5.0, window.getMean(), 0.001);
        assertEquals(2.0, window.getStandardDeviation(), 0.001);
    }

    @Test
    @DisplayName("Empty window returns 0 for all statistics")
    void emptyWindowReturnsZero() {
        SlidingWindowBuffer window = new SlidingWindowBuffer("test", 10);
        assertEquals(0.0, window.getMean());
        assertEquals(0.0, window.getStandardDeviation());
        assertEquals(0, window.size());
    }

    @Test
    @DisplayName("Running sum stays accurate after many evictions")
    void runningSumAccuracyAfterEvictions() {
        SlidingWindowBuffer window = new SlidingWindowBuffer("test", 5);
        // Add 100 values — window will evict 95 times
        for (int i = 1; i <= 100; i++) {
            window.add((double) i);
        }
        // Last 5 values: 96, 97, 98, 99, 100 — mean = 98.0
        assertEquals(98.0, window.getMean(), 0.001);
    }
}
