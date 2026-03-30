package com.traceiq.collector;

import com.traceiq.model.Span;
import com.traceiq.model.Trace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("TraceAssembler Tests")
class TraceAssemblerTest {

    private Span span(String traceId, String spanId) {
        return new Span(traceId, spanId, "op", "svc", System.nanoTime(), 100_000_000L);
    }

    @Test
    @DisplayName("Spans with same traceId are grouped into one trace")
    void groupsSpansByTraceId() {
        List<Trace> completed = new ArrayList<>();
        TraceAssembler assembler = new TraceAssembler(completed::add);

        assembler.ingest(span("trace-A", "span-1"));
        assembler.ingest(span("trace-A", "span-2"));
        assembler.ingest(span("trace-A", "span-3"));

        assertEquals(1, assembler.getInFlightTraceCount());

        assembler.forceFlush("trace-A");

        assertEquals(1, completed.size());
        assertEquals(3, completed.get(0).getSpanCount());
    }

    @Test
    @DisplayName("Spans from different traces are kept separate")
    void separatesDifferentTraces() {
        List<Trace> completed = new ArrayList<>();
        TraceAssembler assembler = new TraceAssembler(completed::add);

        assembler.ingest(span("trace-A", "span-1"));
        assembler.ingest(span("trace-B", "span-1"));
        assembler.ingest(span("trace-C", "span-1"));

        assertEquals(3, assembler.getInFlightTraceCount());
    }

    @Test
    @DisplayName("forceFlush triggers the onComplete callback")
    void forceFlushFiresCallback() {
        List<Trace> completed = new ArrayList<>();
        TraceAssembler assembler = new TraceAssembler(completed::add);

        assembler.ingest(span("trace-X", "span-1"));
        assembler.ingest(span("trace-X", "span-2"));

        assembler.forceFlush("trace-X");

        assertEquals(1, completed.size());
        assertTrue(completed.get(0).isComplete());
    }

    @Test
    @DisplayName("Flushed trace is removed from in-flight map")
    void flushedTraceRemovedFromInFlight() {
        List<Trace> completed = new ArrayList<>();
        TraceAssembler assembler = new TraceAssembler(completed::add);

        assembler.ingest(span("trace-Y", "span-1"));
        assertEquals(1, assembler.getInFlightTraceCount());

        assembler.forceFlush("trace-Y");
        assertEquals(0, assembler.getInFlightTraceCount());
    }
}
