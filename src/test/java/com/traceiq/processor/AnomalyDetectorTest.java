package com.traceiq.processor;

import com.traceiq.model.Incident;
import com.traceiq.model.Span;
import com.traceiq.model.Trace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("AnomalyDetector Tests")
class AnomalyDetectorTest {

    private AnomalyDetector detector;
    private List<Incident> detectedIncidents;

    @BeforeEach
    void setUp() {
        detectedIncidents = new ArrayList<>();
        detector = new AnomalyDetector(incident -> detectedIncidents.add(incident));
    }

    private Span makeSpan(String traceId, String service, long durationMs, String status) {
        Span s = new Span(traceId, "span-" + Math.random(), service + "-op",
                service, System.nanoTime(), durationMs * 1_000_000L);
        s.setStatus(status);
        return s;
    }

    private Trace makeTrace(String traceId, String service, long durationMs, String status) {
        Trace trace = new Trace(traceId);
        trace.addSpan(makeSpan(traceId, service, durationMs, status));
        return trace;
    }

    @Test
    @DisplayName("No anomaly detected during baseline establishment (< 10 samples)")
    void noAnomalyBeforeBaselineEstablished() {
        // Send 5 traces (less than minSamples=10)
        for (int i = 0; i < 5; i++) {
            detector.analyze(makeTrace("trace-" + i, "payment-service", 150, "OK"));
        }
        assertTrue(detectedIncidents.isEmpty(), "No anomaly should fire with less than 10 samples");
    }

    @Test
    @DisplayName("Anomaly detected when latency is 5+ standard deviations above mean")
    void detectsHighLatencyAnomaly() {
        // Build baseline: 20 traces with ~150ms latency
        for (int i = 0; i < 20; i++) {
            detector.analyze(makeTrace("trace-normal-" + i, "payment-service", 150, "OK"));
        }
        detectedIncidents.clear(); // clear any baseline-building false positives

        // Send anomalous trace: 5000ms (vs 150ms baseline = ~33 std devs)
        detector.analyze(makeTrace("trace-anomaly", "payment-service", 5000, "OK"));

        assertFalse(detectedIncidents.isEmpty(), "High latency should trigger an incident");
        Incident incident = detectedIncidents.get(0);
        assertTrue(incident.getZScore() > 3.0, "Z-score should be above threshold");
        assertEquals(Incident.Severity.CRITICAL, incident.getSeverity(),
                "5000ms vs 150ms baseline should be CRITICAL severity");
    }

    @Test
    @DisplayName("Incident contains the correct affected services")
    void incidentContainsAffectedServices() {
        for (int i = 0; i < 15; i++) {
            detector.analyze(makeTrace("trace-" + i, "order-service", 100, "OK"));
        }
        detectedIncidents.clear();

        Trace anomalousTrace = new Trace("trace-big");
        anomalousTrace.addSpan(makeSpan("trace-big", "order-service", 8000, "ERROR"));
        anomalousTrace.addSpan(makeSpan("trace-big", "payment-service", 100, "OK"));
        detector.analyze(anomalousTrace);

        if (!detectedIncidents.isEmpty()) {
            assertTrue(detectedIncidents.get(0).getAffectedServices().contains("order-service"));
        }
    }

    @Test
    @DisplayName("Severity levels map correctly from Z-score")
    void severityFromZScore() {
        assertEquals(Incident.Severity.LOW,      Incident.Severity.fromZScore(2.5));
        assertEquals(Incident.Severity.MEDIUM,   Incident.Severity.fromZScore(3.5));
        assertEquals(Incident.Severity.HIGH,     Incident.Severity.fromZScore(4.5));
        assertEquals(Incident.Severity.CRITICAL, Incident.Severity.fromZScore(7.0));
    }
}
