package com.traceiq.collector;

import com.traceiq.model.Span;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for SpanParser.
 *
 * WHAT WE'RE TESTING:
 * 1. Happy path — valid JSON produces a valid Span
 * 2. Missing required fields — parser rejects incomplete spans
 * 3. Malformed JSON — parser doesn't crash on garbage input
 * 4. Null/empty input — graceful handling
 *
 * TEST PHILOSOPHY:
 * Each test verifies ONE behavior. When a test fails, you know EXACTLY what broke.
 * Don't test multiple things in one test — it makes failures harder to diagnose.
 */
@DisplayName("SpanParser Tests")
class SpanParserTest {

    private SpanParser parser;

    @BeforeEach
    void setUp() {
        parser = new SpanParser();
    }

    @Test
    @DisplayName("Valid JSON span is parsed correctly")
    void parseValidSpan() {
        String json = """
                {
                    "traceId": "abc123",
                    "spanId": "span001",
                    "operationName": "POST /checkout",
                    "serviceName": "api-gateway",
                    "startTimeNanos": 1700000000000000000,
                    "durationNanos": 80000000,
                    "status": "OK"
                }
                """;

        Optional<Span> result = parser.parse(json);

        assertTrue(result.isPresent(), "Valid JSON should produce a Span");
        Span span = result.get();
        assertEquals("abc123", span.getTraceId());
        assertEquals("span001", span.getSpanId());
        assertEquals("POST /checkout", span.getOperationName());
        assertEquals("api-gateway", span.getServiceName());
        assertEquals(80.0, span.getDurationMillis(), 0.01);
    }

    @Test
    @DisplayName("Span with missing traceId is rejected")
    void rejectsMissingTraceId() {
        String json = """
                {
                    "spanId": "span001",
                    "operationName": "POST /checkout",
                    "serviceName": "api-gateway",
                    "startTimeNanos": 1700000000000000000,
                    "durationNanos": 80000000
                }
                """;

        Optional<Span> result = parser.parse(json);
        assertTrue(result.isEmpty(), "Span without traceId should be rejected");
    }

    @Test
    @DisplayName("Span with missing spanId is rejected")
    void rejectsMissingSpanId() {
        String json = """
                {
                    "traceId": "abc123",
                    "operationName": "POST /checkout",
                    "serviceName": "api-gateway",
                    "startTimeNanos": 1700000000000000000,
                    "durationNanos": 80000000
                }
                """;

        Optional<Span> result = parser.parse(json);
        assertTrue(result.isEmpty(), "Span without spanId should be rejected");
    }

    @Test
    @DisplayName("Malformed JSON returns empty without throwing")
    void handlesMalformedJson() {
        assertDoesNotThrow(() -> {
            Optional<Span> result = parser.parse("{this is not valid json}");
            assertTrue(result.isEmpty());
        });
    }

    @Test
    @DisplayName("Null input returns empty without throwing")
    void handlesNullInput() {
        assertDoesNotThrow(() -> {
            Optional<Span> result = parser.parse(null);
            assertTrue(result.isEmpty());
        });
    }

    @Test
    @DisplayName("Extra unknown fields are ignored (forward compatibility)")
    void ignoresUnknownFields() {
        String json = """
                {
                    "traceId": "abc123",
                    "spanId": "span001",
                    "operationName": "GET /health",
                    "serviceName": "health-service",
                    "startTimeNanos": 1700000000000000000,
                    "durationNanos": 5000000,
                    "unknownField": "this should be ignored",
                    "anotherFutureField": 42
                }
                """;

        Optional<Span> result = parser.parse(json);
        assertTrue(result.isPresent(), "Unknown fields should be ignored, not cause rejection");
    }

    @Test
    @DisplayName("getDurationMillis converts nanoseconds correctly")
    void durationMillisConversion() {
        String json = """
                {
                    "traceId": "t1",
                    "spanId": "s1",
                    "operationName": "op",
                    "serviceName": "svc",
                    "startTimeNanos": 1700000000000000000,
                    "durationNanos": 2500000000
                }
                """;

        Span span = parser.parse(json).orElseThrow();
        assertEquals(2500.0, span.getDurationMillis(), 0.01);
    }
}
