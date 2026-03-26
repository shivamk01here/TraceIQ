package com.traceiq.collector;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.traceiq.model.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * Parses raw JSON bytes received over TCP into Span objects.
 *
 * ANALOGY: This is like the customs officer at the airport.
 * Data comes in as raw bytes (luggage). SpanParser opens it, verifies it's valid,
 * and converts it to a proper Span object (clears customs).
 * Invalid data is rejected here — before it pollutes your system.
 *
 * WHY parse here vs inside the NIO server?
 * Single Responsibility Principle: NIO server handles I/O, SpanParser handles validation.
 * This makes both easier to test independently. You can test parsing without a TCP server.
 *
 * THREAD SAFETY: ObjectMapper is thread-safe after configuration.
 * Shared single instance → avoids expensive re-creation per request (Zomato processes
 * thousands of orders/second — can't create new ObjectMapper for each one!)
 */
public class SpanParser {

    private static final Logger log = LoggerFactory.getLogger(SpanParser.class);

    /**
     * ObjectMapper — Jackson's core class for JSON ↔ Java conversion.
     * WHY static final? Creating ObjectMapper is expensive (reflective type scanning).
     * Create once, reuse everywhere. This is a common Java interview question!
     */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())               // Handle Java 8+ time types
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS); // ISO-8601 strings, not epoch longs

    /**
     * Parses a JSON string into a Span object.
     *
     * Returns Optional.empty() instead of throwing exceptions for bad data.
     * WHY Optional? In a high-throughput system, you don't want one malformed packet
     * to crash the whole server. Return empty, log the error, continue processing.
     * This is the "fault tolerance" principle — handle bad input gracefully.
     *
     * @param json Raw JSON string from the TCP socket
     * @return Optional<Span> — present if valid, empty if malformed
     */
    public Optional<Span> parse(String json) {
        if (json == null || json.isBlank()) {
            log.debug("Received null or blank JSON, skipping");
            return Optional.empty();
        }

        try {
            Span span = MAPPER.readValue(json, Span.class);

            // Validate required fields — don't let incomplete spans through
            if (!isValid(span)) {
                log.warn("Span missing required fields, rejecting: {}", json.substring(0, Math.min(100, json.length())));
                return Optional.empty();
            }

            log.debug("Successfully parsed span: {}", span);
            return Optional.of(span);

        } catch (Exception e) {
            // Log at WARN not ERROR — bad client data is expected occasionally
            log.warn("Failed to parse span JSON: {} | Error: {}", 
                    json.substring(0, Math.min(100, json.length())), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Validates that the span has all required fields.
     * A span without a traceId is useless — we can't assemble it into a trace.
     * A span without a spanId is ambiguous — we can't deduplicate it.
     */
    private boolean isValid(Span span) {
        if (span.getTraceId() == null || span.getTraceId().isBlank()) {
            log.debug("Span rejected: missing traceId");
            return false;
        }
        if (span.getSpanId() == null || span.getSpanId().isBlank()) {
            log.debug("Span rejected: missing spanId");
            return false;
        }
        if (span.getOperationName() == null || span.getOperationName().isBlank()) {
            log.debug("Span rejected: missing operationName");
            return false;
        }
        if (span.getStartTimeNanos() <= 0) {
            log.debug("Span rejected: invalid startTimeNanos={}", span.getStartTimeNanos());
            return false;
        }
        return true;
    }

    /**
     * Serializes a Span back to JSON (used for debugging and metrics endpoint).
     */
    public String serialize(Span span) {
        try {
            return MAPPER.writeValueAsString(span);
        } catch (Exception e) {
            log.error("Failed to serialize span: {}", e.getMessage());
            return "{}";
        }
    }

    /** Exposes the ObjectMapper for other classes that need JSON handling */
    public static ObjectMapper getMapper() {
        return MAPPER;
    }
}
