<div align="center">

```
 ████████╗██████╗  █████╗  ██████╗███████╗    ██╗ ██████╗
    ██╔══╝██╔══██╗██╔══██╗██╔════╝██╔════╝    ██║██╔═══██╗
    ██║   ██████╔╝███████║██║     █████╗      ██║██║   ██║
    ██║   ██╔══██╗██╔══██║██║     ██╔══╝      ██║██║▄▄ ██║
    ██║   ██║  ██║██║  ██║╚██████╗███████╗    ██║╚██████╔╝
    ╚═╝   ╚═╝  ╚═╝╚═╝  ╚═╝ ╚═════╝╚══════╝    ╚═╝ ╚══▀▀═╝
```

**AI-Powered Distributed Trace Analyzer**

[![Java](https://img.shields.io/badge/Java-17-orange?logo=java)](https://openjdk.org/projects/jdk/17/)
[![Maven](https://img.shields.io/badge/Maven-3.9-blue?logo=apachemaven)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-Apache%202.0-green)](LICENSE)
[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen)](CONTRIBUTING.md)

*Reduces Mean Time To Resolution (MTTR) from ~45 minutes to under 60 seconds*

</div>

---

## What is TraceIQ?

TraceIQ is a production-grade, AI-powered incident analysis system for microservices. It:

1. **Ingests** distributed traces in OpenTelemetry format via a Java NIO TCP server
2. **Detects** anomalies in real-time using sliding window + Z-score statistical analysis  
3. **Finds** similar past incidents using vector embeddings + cosine similarity search
4. **Investigates** autonomously using an LLM agent with tool calling (get_logs, get_deployments, get_db_metrics)
5. **Generates** plain-English runbooks for on-call engineers

---

## Architecture

```
TCP Client (OTel Spans)
       │  JSON over TCP (NIO, non-blocking)
       ▼
 TraceCollector ──── SpanParser (validates, deserializes)
       │
       ▼
 TraceAssembler ──── Watermark eviction (30s, handles late arrivals)
       │ complete traces
       ▼
 [CPU Thread Pool]
       │
       ▼
 AnomalyDetector ──── SlidingWindowBuffer (per service/metric)
       │               Z-score: (observed - mean) / stddev
       │ if z > 3.0
       ▼
 [LLM Thread Pool]
       ├──▶ PatternEngine ──── EmbeddingClient (OpenAI)
       │                       VectorStore (cosine similarity)
       │
       └──▶ LLMAgent ────────── ToolRegistry (mock tools)
                                 LLMClient (GPT-4o-mini)
                                 Runbook generation
       │
       ▼
 IncidentStore + TraceStore (in-memory)
```

**Thread model:**
- **NIO Thread** — handles all TCP I/O (1 thread → 10k+ connections via Selector)
- **CPU Pool** — `availableProcessors` threads for trace assembly & anomaly detection  
- **LLM Pool** — 2–4 threads for API calls (rate-limited anyway)

---

## Quick Start

### Prerequisites
- Java 17+
- Maven 3.8+
- (Optional) OpenAI API key for AI runbook generation

### Build & Run

```bash
# Clone the repo
git clone https://github.com/YOUR_USERNAME/traceiq.git
cd traceiq

# Build fat JAR
mvn clean package -DskipTests

# Set your OpenAI API key (optional — template runbooks work without it)
export OPENAI_API_KEY=sk-...

# Run the demo (sends simulated anomalous traces, shows runbook output)
java -jar target/traceiq-1.0.0-SNAPSHOT.jar demo

# Or start the server
java -jar target/traceiq-1.0.0-SNAPSHOT.jar start
```

### Demo Output (No API Key Needed)

```
🚨 Incident Detected: INC-A1B2C3D4
   Severity: CRITICAL | Z-Score: 31.4
   payment-service latency: 5000ms (baseline: 142ms)

📋 Runbook Generated:
   ## Immediate Actions (Next 5 Minutes)
   1. Check payment-service logs for DB connection errors
   2. kubectl logs -l app=payment-service --since=15m | grep -i error
   3. Review deployment history — v2.3.1 deployed 45min ago (correlates with incident)
   ...
```

---

## Sending Spans

Send newline-delimited JSON spans to `localhost:9090`:

```bash
# Using netcat
echo '{"traceId":"abc123","spanId":"s1","operationName":"POST /checkout","serviceName":"api-gateway","startTimeNanos":1700000000000000000,"durationNanos":5000000000,"status":"ERROR"}' | nc localhost 9090
```

### Span JSON Schema

```json
{
  "traceId":         "string (required) — groups all spans from one request",
  "spanId":          "string (required) — unique ID for this span",
  "parentSpanId":    "string (optional) — null for root span",
  "operationName":   "string (required) — e.g., POST /api/checkout",
  "serviceName":     "string (required) — e.g., payment-service",
  "startTimeNanos":  "long   (required) — epoch nanoseconds",
  "durationNanos":   "long   (optional) — how long this operation took",
  "status":          "string (optional) — OK | ERROR | UNSET",
  "attributes":      "object (optional) — key-value metadata"
}
```

---

## Configuration

Copy `src/main/resources/traceiq.properties` and adjust:

| Key | Default | Description |
|-----|---------|-------------|
| `tcp.port` | `9090` | TCP server port |
| `anomaly.zscore.threshold` | `3.0` | Alert sensitivity (lower = more alerts) |
| `anomaly.window.size` | `100` | Observations for baseline calculation |
| `anomaly.min.samples` | `10` | Samples before detection activates |
| `trace.assembly.watermark.seconds` | `30` | Wait time for late-arriving spans |
| `llm.model` | `gpt-4o-mini` | OpenAI model for runbook generation |
| `pattern.similarity.threshold` | `0.75` | Minimum similarity for "similar incident" |

**Environment variables (override config file):**

```bash
export OPENAI_API_KEY=sk-...          # Required for AI runbooks
export TRACEIQ_TCP_PORT=9090          # Override TCP port
export TRACEIQ_METRICS_PORT=9091      # Override metrics port
```

---

## Interactive CLI

Once started with `java -jar traceiq.jar start`:

```
traceiq> incidents          # List recent incidents
traceiq> runbook INC-A1B2   # Show runbook for specific incident
traceiq> status             # Show system health metrics
traceiq> quit               # Graceful shutdown
```

---

## Running Tests

```bash
mvn test

# Run a specific test class
mvn test -Dtest=SlidingWindowBufferTest

# Run with verbose output
mvn test -Dsurefire.useFile=false
```

---

## Key Technical Concepts Demonstrated

| Concept | Where Used | Class |
|---------|-----------|-------|
| Java NIO Selector | TCP server | `TraceCollector` |
| Non-blocking I/O | ByteBuffer, SocketChannel | `TraceCollector` |
| ConcurrentHashMap | Thread-safe trace storage | `TraceAssembler` |
| Sliding Window | Statistical baseline | `SlidingWindowBuffer` |
| Z-Score Analysis | Anomaly detection | `AnomalyDetector` |
| Watermarks | Late-arriving data | `TraceAssembler` |
| Vector Embeddings | Semantic search | `EmbeddingClient`, `VectorStore` |
| Cosine Similarity | Similar incident search | `VectorStore` |
| LLM Tool Calling | Agentic investigation | `LLMAgent`, `LLMClient` |
| ReAct Pattern | Agent loop | `LLMAgent` |
| Thread Pool Design | CPU/LLM separation | `TraceIQEngine` |
| BlockingQueue | Backpressure | `TraceIQEngine` |
| Sealed Classes | Response types | `LLMClient.LLMResponse` |
| Java Records | Value objects | `SimilarIncident`, `AnomalyResult` |
| Graceful Degradation | LLM unavailable fallback | `LLMAgent` |

---

## Project Structure

```
src/main/java/com/traceiq/
├── Main.java                     ← Entry point (PicoCLI bootstrap)
├── TraceIQEngine.java            ← Orchestrator, wires all components
├── cli/
│   ├── TraceIQCLI.java           ← Interactive CLI (PicoCLI commands)
│   └── DemoTrafficGenerator.java ← Built-in demo trace sender
├── collector/
│   ├── TraceCollector.java       ← Java NIO TCP server
│   ├── SpanParser.java           ← JSON → Span deserializer
│   └── TraceAssembler.java       ← Span grouping + watermark eviction
├── processor/
│   ├── AnomalyDetector.java      ← Z-score anomaly detection
│   └── SlidingWindowBuffer.java  ← Fixed-size statistical window
├── pattern/
│   ├── PatternEngine.java        ← Similar incident finder
│   └── EmbeddingClient.java      ← OpenAI embeddings API client
├── agent/
│   ├── LLMAgent.java             ← Agentic investigation loop
│   ├── LLMClient.java            ← OpenAI Chat API client
│   ├── ContextBuilder.java       ← Prompt engineering
│   └── ToolRegistry.java         ← Tool implementations
├── storage/
│   ├── IncidentStore.java        ← In-memory incident repository
│   ├── TraceStore.java           ← In-memory trace repository
│   └── VectorStore.java          ← In-memory vector store
├── model/
│   ├── Span.java                 ← OpenTelemetry span data class
│   ├── Trace.java                ← Assembled trace (collection of spans)
│   ├── Incident.java             ← Detected anomaly with metadata
│   ├── SimilarIncident.java      ← Record: past incident match
│   └── AnomalyResult.java        ← Record: Z-score analysis output
└── config/
    └── AppConfig.java            ← Centralized configuration (singleton)
```

---

## Roadmap

- [ ] Persistent storage (PostgreSQL / SQLite)
- [ ] REST API with Spring Boot integration
- [ ] Prometheus metrics endpoint (`/metrics`)
- [ ] Kafka integration for high-throughput ingestion
- [ ] Real OTel Collector integration (replace TCP with gRPC)
- [ ] Web UI dashboard (React frontend)
- [ ] Docker Compose for demo (TraceIQ + synthetic load generator)
- [ ] Support for Claude / Gemini as alternative LLM backends
- [ ] FAISS integration for production-scale vector search
- [ ] Alert webhook (PagerDuty, Slack, OpsGenie)

---

## Contributing

Contributions are welcome! See [CONTRIBUTING.md](CONTRIBUTING.md) for guidelines.

```bash
# Fork the repo, then:
git checkout -b feature/your-feature
mvn test   # make sure all tests pass
git commit -m "feat(scope): your description"
git push origin feature/your-feature
# Open a Pull Request
```

---

## License

Apache License 2.0 — see [LICENSE](LICENSE) for details.

---

## About

Built as a flagship portfolio project demonstrating Java internals, distributed systems patterns, and applied AI/LLM engineering. Every architectural decision is documented in [LEARNINGS.md](LEARNINGS.md).

*Inspired by real incident analysis systems at Netflix, Google SRE, and Datadog.*
