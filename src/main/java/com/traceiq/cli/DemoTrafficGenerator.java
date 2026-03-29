package com.traceiq.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceiq.collector.SpanParser;
import com.traceiq.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.PrintWriter;
import java.net.Socket;
import java.util.*;

/**
 * Generates simulated trace traffic for the demo.
 *
 * Sends real JSON spans over TCP to localhost:9090.
 * Simulates two scenarios:
 * 1. Normal traffic (10 traces) — builds the statistical baseline
 * 2. Anomalous traffic (3 traces) — high latency payment service
 *
 * This is how you demo TraceIQ without a real distributed system:
 * the demo generator IS the "distributed system".
 */
public class DemoTrafficGenerator {

    private static final Logger log = LoggerFactory.getLogger(DemoTrafficGenerator.class);
    private final ObjectMapper mapper = SpanParser.getMapper();
    private final Random random = new Random(42); // fixed seed = reproducible demo

    public void run() {
        int port = AppConfig.getInstance().getTcpPort();

        try (Socket socket = new Socket("localhost", port);
             PrintWriter writer = new PrintWriter(socket.getOutputStream(), true)) {

            System.out.println("Connected to TraceIQ on port " + port);

            // Phase 1: Send normal traces to build baseline (Z-score needs min 10 samples)
            System.out.println("Sending 15 normal traces to build baseline...");
            for (int i = 0; i < 15; i++) {
                sendNormalTrace(writer, "trace-normal-" + i);
                Thread.sleep(50); // small delay between traces
            }

            // Phase 2: Send anomalous traces — payment service latency spike
            System.out.println("Sending anomalous traces (payment-service latency spike)...");
            for (int i = 0; i < 3; i++) {
                sendAnomalousTrace(writer, "trace-anomaly-" + i);
                Thread.sleep(50);
            }

            System.out.println("✅ Demo traffic sent. Waiting for TraceIQ to analyze...");

        } catch (Exception e) {
            System.out.println("⚠️  Could not connect to TraceIQ. Is it running? Error: " + e.getMessage());
        }
    }

    private void sendNormalTrace(PrintWriter writer, String traceId) throws Exception {
        // Normal checkout flow: api-gateway → order-service → payment-service → notification
        List<Map<String, Object>> spans = List.of(
            buildSpan(traceId, "span-1", null, "POST /api/checkout", "api-gateway",
                    System.nanoTime(), ms(80 + random.nextInt(20)), "OK"),
            buildSpan(traceId, "span-2", "span-1", "processOrder", "order-service",
                    System.nanoTime(), ms(40 + random.nextInt(10)), "OK"),
            buildSpan(traceId, "span-3", "span-2", "chargeCard", "payment-service",
                    System.nanoTime(), ms(120 + random.nextInt(40)), "OK"),
            buildSpan(traceId, "span-4", "span-1", "sendConfirmation", "notification-service",
                    System.nanoTime(), ms(15 + random.nextInt(5)), "OK")
        );
        sendSpans(writer, spans);
    }

    private void sendAnomalousTrace(PrintWriter writer, String traceId) throws Exception {
        // Anomalous: payment-service takes 5 seconds (normal: ~140ms)
        List<Map<String, Object>> spans = List.of(
            buildSpan(traceId, "span-1", null, "POST /api/checkout", "api-gateway",
                    System.nanoTime(), ms(5200), "OK"),
            buildSpan(traceId, "span-2", "span-1", "processOrder", "order-service",
                    System.nanoTime(), ms(45), "OK"),
            buildSpan(traceId, "span-3", "span-2", "chargeCard", "payment-service",
                    System.nanoTime(), ms(5000), "ERROR"),  // ← THE ANOMALY
            buildSpan(traceId, "span-4", "span-1", "sendConfirmation", "notification-service",
                    System.nanoTime(), ms(12), "OK")
        );
        sendSpans(writer, spans);
    }

    private void sendSpans(PrintWriter writer, List<Map<String, Object>> spans) throws Exception {
        for (Map<String, Object> span : spans) {
            String json = mapper.writeValueAsString(span);
            writer.println(json); // println adds \n delimiter
        }
    }

    private Map<String, Object> buildSpan(String traceId, String spanId, String parentSpanId,
                                           String operation, String service,
                                           long startNanos, long durationNanos, String status) {
        Map<String, Object> span = new LinkedHashMap<>();
        span.put("traceId", traceId);
        span.put("spanId", spanId);
        if (parentSpanId != null) span.put("parentSpanId", parentSpanId);
        span.put("operationName", operation);
        span.put("serviceName", service);
        span.put("startTimeNanos", startNanos);
        span.put("durationNanos", durationNanos);
        span.put("status", status);
        span.put("attributes", Map.of("env", "demo", "version", "v2.3.1"));
        return span;
    }

    /** Convert milliseconds to nanoseconds */
    private long ms(long millis) {
        return millis * 1_000_000L;
    }
}
