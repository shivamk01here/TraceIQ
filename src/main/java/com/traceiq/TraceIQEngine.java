package com.traceiq;

import com.traceiq.agent.LLMAgent;
import com.traceiq.collector.TraceAssembler;
import com.traceiq.collector.TraceCollector;
import com.traceiq.model.Incident;
import com.traceiq.model.Trace;
import com.traceiq.pattern.PatternEngine;
import com.traceiq.processor.AnomalyDetector;
import com.traceiq.storage.IncidentStore;
import com.traceiq.storage.TraceStore;
import com.traceiq.storage.VectorStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.*;

/**
 * The TraceIQ Engine — wires all components together.
 *
 * ARCHITECTURE — The Data Pipeline:
 *
 *   TCP Client (OTel Spans)
 *        │  (NIO TCP, non-blocking)
 *        ▼
 *   TraceCollector  ─── SpanParser (validates JSON)
 *        │
 *        ▼
 *   TraceAssembler  ─── Watermark eviction (30s)
 *        │ (complete traces)
 *        ▼
 *   [CPU Thread Pool]
 *        │
 *        ▼
 *   AnomalyDetector ─── SlidingWindowBuffer (per metric)
 *        │               Z-score calculation
 *        │ (if anomaly detected)
 *        ▼
 *   [LLM Thread Pool]
 *        │
 *        ├──▶ PatternEngine ─── EmbeddingClient (OpenAI)
 *        │                      VectorStore (cosine similarity)
 *        │
 *        └──▶ LLMAgent ─── ToolRegistry (get_logs, get_deployments, etc.)
 *                           LLMClient (OpenAI Chat API)
 *                           Generates Runbook
 *
 *   All results → IncidentStore / TraceStore (in-memory)
 *
 * THREAD POOL DESIGN:
 * - NIO Thread: Handles all TCP I/O (1 thread can handle 10k+ connections)
 * - CPU Pool: Trace assembly & anomaly detection (CPU-bound, = # of cores)
 * - LLM Pool: Embedding + LLM calls (I/O-bound, small pool, API rate-limited anyway)
 *
 * WHY separate pools?
 * Mixing fast CPU tasks with slow LLM calls (5-30s) in one pool causes head-of-line blocking.
 * A slow LLM call occupies a thread, preventing fast anomaly detection from running.
 * Separate pools = each subsystem gets its own resources.
 * This is how Netflix, Twitter, and Uber design their service thread models.
 */
public class TraceIQEngine {

    private static final Logger log = LoggerFactory.getLogger(TraceIQEngine.class);

    // ─── Core Components ─────────────────────────────────────────────────

    private final TraceStore traceStore;
    private final IncidentStore incidentStore;
    private final VectorStore vectorStore;
    private final PatternEngine patternEngine;
    private final LLMAgent llmAgent;
    private final AnomalyDetector anomalyDetector;
    private final TraceAssembler traceAssembler;
    private final TraceCollector traceCollector;

    // ─── Thread Pools ─────────────────────────────────────────────────────

    /**
     * CPU-bound work: trace analysis, anomaly detection.
     * Size = available processors (maximize CPU utilization, avoid context switching).
     */
    private final ExecutorService cpuPool;

    /**
     * I/O-bound work: LLM API calls, embedding API calls.
     * Size = small fixed pool (API rate limits restrict throughput anyway).
     * These threads spend most time WAITING for HTTP responses.
     */
    private final ExecutorService llmPool;

    /**
     * Bounded queue for CPU work — provides backpressure.
     * If anomaly detection can't keep up with incoming traces, queue fills up.
     * At capacity: new work is dropped (with logging) rather than OOM-ing the JVM.
     */
    private final BlockingQueue<Runnable> cpuQueue;

    private volatile boolean started = false;
    private Thread nioThread;

    // ─── Constructor ─────────────────────────────────────────────────────

    public TraceIQEngine() {
        // Storage layer
        this.traceStore = new TraceStore();
        this.incidentStore = new IncidentStore();
        this.vectorStore = new VectorStore();

        // Processing layer
        this.patternEngine = new PatternEngine(vectorStore);
        this.llmAgent = new LLMAgent(traceStore, incidentStore);

        // Anomaly detector — fires incidents when anomalies found
        this.anomalyDetector = new AnomalyDetector(this::onIncidentDetected);

        // Trace assembler — fires complete traces to anomaly detector
        this.traceAssembler = new TraceAssembler(this::onTraceComplete);

        // TCP server — feeds spans to trace assembler
        this.traceCollector = new TraceCollector(traceAssembler);

        // Thread pools
        int cpuCores = Runtime.getRuntime().availableProcessors();
        this.cpuQueue = new ArrayBlockingQueue<>(1000); // backpressure at 1000 pending tasks
        this.cpuPool = new ThreadPoolExecutor(
                cpuCores, cpuCores,          // core = max = cpuCores (fixed size)
                0L, TimeUnit.MILLISECONDS,
                cpuQueue,
                r -> {
                    Thread t = new Thread(r, "traceiq-cpu-" + System.nanoTime() % 1000);
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy() // backpressure: caller runs task if queue full
        );

        this.llmPool = new ThreadPoolExecutor(
                2, 4,                        // 2 core, 4 max LLM threads
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(50), // smaller queue — LLM calls are slow
                r -> {
                    Thread t = new Thread(r, "traceiq-llm-" + System.nanoTime() % 100);
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardOldestPolicy() // drop oldest LLM task if overloaded
        );

        log.info("TraceIQEngine initialized — cpuPool={} threads, llmPool=2-4 threads", cpuCores);
    }

    // ─── Lifecycle ────────────────────────────────────────────────────────

    /**
     * Starts all components.
     * Order matters: start storage first, then processors, then the TCP server last.
     * (Don't accept connections before processors are ready — you'd lose spans.)
     */
    public void start() throws IOException {
        if (started) {
            log.warn("TraceIQEngine already started");
            return;
        }

        log.info("Starting TraceIQ Engine...");

        // Start the TCP server
        traceCollector.start();

        // Run NIO event loop in its own thread
        nioThread = new Thread(traceCollector, "traceiq-nio-server");
        nioThread.setDaemon(false); // non-daemon: JVM won't exit while this is running
        nioThread.start();

        started = true;
        log.info("✅ TraceIQ Engine started successfully!");
        log.info("   → Listening for spans on TCP port {}", com.traceiq.config.AppConfig.getInstance().getTcpPort());
        log.info("   → LLM agent: {}", llmAgent != null ? "enabled" : "disabled");
        log.info("   → Pattern engine: {}", patternEngine.isEnabled() ? "enabled" : "disabled");
    }

    /**
     * Graceful shutdown — in reverse start order.
     * Stop accepting → flush in-flight → stop processors.
     */
    public void shutdown() {
        log.info("Shutting down TraceIQ Engine...");

        // Stop accepting new connections
        traceCollector.stop();

        // Flush all in-flight traces
        traceAssembler.shutdown();

        // Shutdown thread pools
        cpuPool.shutdown();
        llmPool.shutdown();

        try {
            cpuPool.awaitTermination(30, TimeUnit.SECONDS);
            llmPool.awaitTermination(60, TimeUnit.SECONDS); // LLM calls can take a while
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        started = false;
        log.info("TraceIQ Engine shutdown complete.");
        log.info("Final stats: traces={}, incidents={}, windows={}",
                traceStore.getCount(), incidentStore.getCount(), anomalyDetector.getWindowCount());
    }

    // ─── Internal event handlers ─────────────────────────────────────────

    /**
     * Called when TraceAssembler has a complete trace.
     * Dispatches to CPU pool for anomaly analysis.
     *
     * WHY CompletableFuture?
     * Fire-and-forget async execution with proper error handling.
     * The NIO thread (which calls this) must NOT block on anomaly detection.
     * We submit to cpuPool and return immediately.
     */
    private void onTraceComplete(Trace trace) {
        // Store the raw trace (LLM agent will need it later for context)
        traceStore.save(trace);

        // Submit anomaly detection to CPU pool (non-blocking from NIO thread's perspective)
        CompletableFuture.runAsync(() -> {
            try {
                anomalyDetector.analyze(trace);
            } catch (Exception e) {
                log.error("Error analyzing trace {}: {}", trace.getTraceId(), e.getMessage(), e);
            }
        }, cpuPool);
    }

    /**
     * Called when AnomalyDetector creates an incident.
     * Dispatches to LLM pool for pattern matching + runbook generation.
     */
    private void onIncidentDetected(Incident incident) {
        // Save immediately so it's visible in status queries
        incidentStore.save(incident);

        // Submit LLM investigation to its own pool (slow, I/O-bound)
        CompletableFuture.runAsync(() -> {
            try {
                // Phase 4: Find similar past incidents
                var similarIncidents = patternEngine.findSimilarIncidents(incident);
                incident.setSimilarIncidents(similarIncidents);

                // Phase 5: LLM agent investigates + generates runbook
                String runbook = llmAgent.investigate(incident, similarIncidents);

                log.info("🎯 Investigation complete for {}: runbook={} chars",
                        incident.getIncidentId(), runbook.length());

            } catch (Exception e) {
                log.error("Error investigating incident {}: {}", incident.getIncidentId(), e.getMessage(), e);
            }
        }, llmPool);
    }

    // ─── Public API ──────────────────────────────────────────────────────

    public IncidentStore getIncidentStore() { return incidentStore; }
    public TraceStore getTraceStore() { return traceStore; }
    public TraceCollector getTraceCollector() { return traceCollector; }
    public AnomalyDetector getAnomalyDetector() { return anomalyDetector; }
    public boolean isStarted() { return started; }
}
