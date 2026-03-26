package com.traceiq.collector;

import com.traceiq.config.AppConfig;
import com.traceiq.model.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Java NIO TCP Server — the front door of TraceIQ.
 *
 * WHAT IS NIO?
 * Traditional I/O (java.io): One thread per connection.
 * If you have 1000 clients, you need 1000 threads. Each thread uses ~1MB stack = 1GB RAM just for stacks.
 * Thread switching overhead becomes massive.
 *
 * NIO (Non-blocking I/O): ONE thread handles ALL connections.
 * Uses an OS-level mechanism called "I/O multiplexing" (select/epoll/kqueue).
 * The OS tells your thread: "hey, these 7 sockets have data ready to read."
 * Your thread processes only those 7, then goes back to waiting.
 *
 * ANALOGY: 
 * Blocking I/O = One waiter per table (waiter stands at YOUR table doing nothing while you eat)
 * NIO = One waiter for 50 tables (waiter circulates, only visits tables that need attention)
 * 
 * The "circulation" mechanism is the SELECTOR. It's the core of Java NIO.
 *
 * COMPONENTS:
 * - ServerSocketChannel: Listens for new TCP connections (like your restaurant's front door)
 * - SocketChannel: One per connected client (each table)
 * - Selector: Monitors all channels for events
 * - ByteBuffer: Where incoming bytes are stored for processing
 * - SelectionKey: Represents a (channel, selector) pairing with interest ops
 *
 * EVENTS (SelectionKey operations):
 * - OP_ACCEPT: New client wants to connect
 * - OP_READ: Client sent data — ready to read
 * - OP_WRITE: Socket is ready to write (we rarely use this in TraceIQ)
 *
 * INTERVIEW GOLD: "I used Java NIO Selector because it allows a single thread to
 * multiplex across thousands of connections with O(n) overhead at the OS level,
 * vs O(n) threads in blocking I/O which has much higher context-switching cost."
 */
public class TraceCollector implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(TraceCollector.class);

    // ─── NIO components ──────────────────────────────────────────────────

    /** The server channel — bound to a TCP port, accepts new connections */
    private ServerSocketChannel serverChannel;

    /**
     * The Selector — the HEART of NIO. 
     * Monitors multiple channels for readiness.
     * selector.select() BLOCKS until at least one channel is ready.
     */
    private Selector selector;

    // ─── Configuration ────────────────────────────────────────────────────

    private final int port;
    private final int bufferSize;

    // ─── Dependencies ─────────────────────────────────────────────────────

    private final SpanParser spanParser;
    private final TraceAssembler traceAssembler;

    // ─── State ────────────────────────────────────────────────────────────

    /** AtomicBoolean — thread-safe flag, no synchronized block needed */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** AtomicLong — thread-safe counter for metrics */
    private final AtomicLong connectionsAccepted = new AtomicLong(0);
    private final AtomicLong bytesReceived = new AtomicLong(0);
    private final AtomicLong spansIngested = new AtomicLong(0);

    // ─── Constructor ─────────────────────────────────────────────────────

    public TraceCollector(TraceAssembler traceAssembler) {
        AppConfig config = AppConfig.getInstance();
        this.port = config.getTcpPort();
        this.bufferSize = config.getTcpBufferSize();
        this.spanParser = new SpanParser();
        this.traceAssembler = traceAssembler;
    }

    // ─── Lifecycle ────────────────────────────────────────────────────────

    /**
     * Starts the NIO server.
     * Called once — then run() handles the event loop.
     */
    public void start() throws IOException {
        // Step 1: Open the Selector (OS-level multiplexor)
        selector = Selector.open();

        // Step 2: Open the ServerSocketChannel (TCP listener)
        serverChannel = ServerSocketChannel.open();

        // Step 3: Configure as NON-BLOCKING — critical for NIO
        // Blocking mode = accept() WAITS for a connection. Non-blocking = returns immediately.
        serverChannel.configureBlocking(false);

        // Step 4: Bind to port (start listening)
        serverChannel.bind(new InetSocketAddress(port), AppConfig.getInstance().getTcpBacklog());

        // Step 5: Register with Selector for ACCEPT events
        // "Tell me when a new client tries to connect"
        serverChannel.register(selector, SelectionKey.OP_ACCEPT);

        running.set(true);
        log.info("TraceCollector started on TCP port {}", port);
    }

    /**
     * The NIO event loop — runs in its own thread.
     *
     * This is THE loop that powers all incoming data.
     * It never blocks for more than the selector timeout.
     * Each iteration handles ALL ready channels.
     */
    @Override
    public void run() {
        log.info("NIO event loop started (thread: {})", Thread.currentThread().getName());

        while (running.get()) {
            try {
                // BLOCK until at least one channel is ready (max 1 second)
                // The "1000ms timeout" ensures we check running.get() periodically
                int readyCount = selector.select(1000);

                if (readyCount == 0) {
                    continue; // Timeout — loop back, check running flag
                }

                // Get the set of keys with ready channels
                Iterator<SelectionKey> keys = selector.selectedKeys().iterator();

                while (keys.hasNext()) {
                    SelectionKey key = keys.next();
                    keys.remove(); // MUST remove, or we'll process it again next iteration

                    if (!key.isValid()) continue; // Channel was closed

                    if (key.isAcceptable()) {
                        handleAccept(key); // New client connected
                    } else if (key.isReadable()) {
                        handleRead(key);   // Existing client sent data
                    }
                }

            } catch (IOException e) {
                if (running.get()) { // Only log if not a shutdown-triggered close
                    log.error("Error in NIO event loop: {}", e.getMessage(), e);
                }
            }
        }

        log.info("NIO event loop stopped");
    }

    /**
     * Handles a new client connection (OP_ACCEPT event).
     *
     * Steps:
     * 1. Accept the connection → get a SocketChannel
     * 2. Configure it as non-blocking
     * 3. Register it with the Selector for READ events
     *
     * WHY register for READ after ACCEPT?
     * ACCEPT means "a new client connected".
     * After accepting, we want to READ their data → register for OP_READ.
     */
    private void handleAccept(SelectionKey key) throws IOException {
        ServerSocketChannel server = (ServerSocketChannel) key.channel();

        // accept() in non-blocking mode: returns null if no connection waiting
        SocketChannel clientChannel = server.accept();
        if (clientChannel == null) return;

        clientChannel.configureBlocking(false);

        // Allocate a dedicated ByteBuffer for this client (stored as attachment)
        // The attachment travels with the SelectionKey — retrieves it during handleRead
        ByteBuffer buffer = ByteBuffer.allocate(bufferSize);
        clientChannel.register(selector, SelectionKey.OP_READ, buffer);

        long connId = connectionsAccepted.incrementAndGet();
        log.info("New connection #{} from {}", connId, clientChannel.getRemoteAddress());
    }

    /**
     * Handles incoming data from a client (OP_READ event).
     *
     * ByteBuffer lifecycle:
     *   allocate(8192) → read(buffer) → flip() → decode → clear()
     *
     * flip(): Switches buffer from WRITE mode to READ mode.
     *   After write: position=bytesWritten, limit=capacity
     *   After flip: position=0, limit=bytesWritten
     *   You MUST flip before reading what you wrote. Forgetting this is a classic NIO bug!
     *
     * Protocol: Each span is a complete JSON object on ONE line (newline-delimited JSON).
     * Clients send: {"traceId":"abc","spanId":"xyz",...}\n
     *
     * This is the simplest framing protocol for a TCP stream.
     * Production systems often use length-prefixed framing instead.
     */
    private void handleRead(SelectionKey key) throws IOException {
        SocketChannel clientChannel = (SocketChannel) key.channel();
        ByteBuffer buffer = (ByteBuffer) key.attachment();

        int bytesRead;
        try {
            bytesRead = clientChannel.read(buffer);
        } catch (IOException e) {
            // Client closed connection ungracefully (e.g., crash)
            log.debug("Client disconnected: {}", e.getMessage());
            key.cancel();
            clientChannel.close();
            return;
        }

        if (bytesRead == -1) {
            // End of stream — client closed connection gracefully
            log.debug("Client closed connection gracefully");
            key.cancel();
            clientChannel.close();
            return;
        }

        bytesReceived.addAndGet(bytesRead);

        // Flip: switch from write mode to read mode
        buffer.flip();

        // Decode bytes to string
        String data = StandardCharsets.UTF_8.decode(buffer).toString();

        // Clear buffer for next read (resets position=0, limit=capacity)
        buffer.clear();

        // Process each newline-delimited JSON span
        String[] lines = data.split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                processSpanJson(trimmed);
            }
        }
    }

    /**
     * Parses and ingests a single span JSON string.
     */
    private void processSpanJson(String json) {
        spanParser.parse(json).ifPresent(span -> {
            traceAssembler.ingest(span);
            spansIngested.incrementAndGet();
            log.debug("Ingested span from traceId={}", span.getTraceId());
        });
    }

    /**
     * Graceful shutdown — closes all channels cleanly.
     * WHY graceful shutdown?
     * Abrupt close = clients get "connection reset" errors and lose data.
     * Graceful close = clients finish current sends, then see clean EOF.
     */
    public void stop() {
        log.info("Stopping TraceCollector...");
        running.set(false);

        // Wake up the blocked selector.select() call so the loop can exit
        if (selector != null && selector.isOpen()) {
            selector.wakeup();
        }

        try {
            if (serverChannel != null) serverChannel.close();
            if (selector != null) selector.close();
        } catch (IOException e) {
            log.warn("Error during shutdown: {}", e.getMessage());
        }

        log.info("TraceCollector stopped. Stats: connections={}, bytes={}, spans={}",
                connectionsAccepted.get(), bytesReceived.get(), spansIngested.get());
    }

    // ─── Metrics ─────────────────────────────────────────────────────────

    public long getConnectionsAccepted() { return connectionsAccepted.get(); }
    public long getBytesReceived() { return bytesReceived.get(); }
    public long getSpansIngested() { return spansIngested.get(); }
    public boolean isRunning() { return running.get(); }
}
