package com.traceiq.cli;

import com.traceiq.TraceIQEngine;
import com.traceiq.model.Incident;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.*;

import java.util.List;
import java.util.Scanner;
import java.util.concurrent.Callable;

/**
 * Interactive CLI for TraceIQ.
 *
 * Uses PicoCLI — a Java library for building professional CLIs.
 * PicoCLI generates help text, parses arguments, handles errors automatically.
 *
 * WHY a CLI vs a REST API?
 * REST API would need a web server dependency (Spring Boot or Jetty).
 * CLI keeps the project lean and demo-able from a terminal.
 * For production, you'd add a REST layer on top of TraceIQEngine.
 *
 * COMMANDS:
 *   traceiq start      — Start the server
 *   traceiq incidents  — List recent incidents
 *   traceiq runbook <id> — Show runbook for an incident
 *   traceiq status     — Show system health
 */
@Command(
    name = "traceiq",
    description = "TraceIQ — AI-Powered Distributed Trace Analyzer",
    mixinStandardHelpOptions = true,
    version = "TraceIQ 1.0.0",
    subcommands = {
        TraceIQCLI.StartCommand.class,
        TraceIQCLI.IncidentsCommand.class,
        TraceIQCLI.RunbookCommand.class,
        TraceIQCLI.StatusCommand.class,
        TraceIQCLI.DemoCommand.class
    }
)
public class TraceIQCLI implements Runnable {

    @Override
    public void run() {
        // No subcommand given — print help
        CommandLine.usage(this, System.out);
    }

    // ─── Start Command ───────────────────────────────────────────────────

    @Command(name = "start", description = "Start the TraceIQ server")
    static class StartCommand implements Callable<Integer> {

        private static final Logger log = LoggerFactory.getLogger(StartCommand.class);

        @Override
        public Integer call() throws Exception {
            System.out.println(BANNER);
            System.out.println("Starting TraceIQ Engine...\n");

            TraceIQEngine engine = new TraceIQEngine();
            engine.start();

            // Add shutdown hook for graceful Ctrl+C handling
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.out.println("\nShutting down TraceIQ...");
                engine.shutdown();
            }));

            System.out.println("TraceIQ is running! Send spans to TCP port 9090");
            System.out.println("Commands: incidents | runbook <id> | status | quit");
            System.out.println("─".repeat(60));

            // Interactive REPL while server is running
            Scanner scanner = new Scanner(System.in);
            while (engine.isStarted()) {
                System.out.print("traceiq> ");
                if (!scanner.hasNextLine()) break;
                String input = scanner.nextLine().trim();

                if (input.isEmpty()) continue;

                String[] parts = input.split("\\s+");
                String cmd = parts[0].toLowerCase();

                switch (cmd) {
                    case "incidents" -> printIncidents(engine, 10);
                    case "runbook" -> {
                        if (parts.length < 2) {
                            System.out.println("Usage: runbook <incident-id>");
                        } else {
                            printRunbook(engine, parts[1]);
                        }
                    }
                    case "status" -> printStatus(engine);
                    case "quit", "exit" -> {
                        engine.shutdown();
                        System.exit(0);
                    }
                    default -> System.out.println("Unknown command. Try: incidents | runbook <id> | status | quit");
                }
            }

            return 0;
        }

        private void printIncidents(TraceIQEngine engine, int limit) {
            List<Incident> incidents = engine.getIncidentStore().getRecent(limit);
            if (incidents.isEmpty()) {
                System.out.println("No incidents detected yet.");
                return;
            }
            System.out.printf("%-15s %-10s %-8s %-8s %s%n",
                    "INCIDENT ID", "SEVERITY", "Z-SCORE", "STATUS", "DESCRIPTION");
            System.out.println("─".repeat(80));
            for (Incident i : incidents) {
                System.out.printf("%-15s %-10s %-8.1f %-8s %s%n",
                        i.getIncidentId(), i.getSeverity(), i.getZScore(),
                        i.getStatus(),
                        i.getAnomalyDescription().substring(0, Math.min(40, i.getAnomalyDescription().length())) + "...");
            }
        }

        private void printRunbook(TraceIQEngine engine, String incidentId) {
            engine.getIncidentStore().findById(incidentId).ifPresentOrElse(
                incident -> {
                    if (incident.getRunbook() == null) {
                        System.out.println("Runbook not yet generated. Status: " + incident.getStatus());
                    } else {
                        System.out.println("\n" + "═".repeat(60));
                        System.out.println(incident.getRunbook());
                        System.out.println("═".repeat(60) + "\n");
                    }
                },
                () -> System.out.println("Incident not found: " + incidentId)
            );
        }

        private void printStatus(TraceIQEngine engine) {
            System.out.println("\n📊 TraceIQ Status");
            System.out.println("─".repeat(40));
            System.out.printf("  Connections accepted : %d%n", engine.getTraceCollector().getConnectionsAccepted());
            System.out.printf("  Spans ingested       : %d%n", engine.getTraceCollector().getSpansIngested());
            System.out.printf("  Traces stored        : %d%n", engine.getTraceStore().getCount());
            System.out.printf("  Incidents detected   : %d%n", engine.getIncidentStore().getCount());
            System.out.printf("  Metric windows       : %d%n", engine.getAnomalyDetector().getWindowCount());
            System.out.println();
        }
    }

    // ─── Incidents Command ────────────────────────────────────────────────

    @Command(name = "incidents", description = "List recent incidents (requires running server state)")
    static class IncidentsCommand implements Callable<Integer> {
        @Option(names = {"-n", "--limit"}, defaultValue = "20", description = "Number of incidents to show")
        int limit;

        @Override
        public Integer call() {
            System.out.println("Use the interactive 'start' command to view real-time incidents.");
            System.out.println("Example: java -jar traceiq.jar start");
            return 0;
        }
    }

    // ─── Runbook Command ──────────────────────────────────────────────────

    @Command(name = "runbook", description = "Show runbook for a specific incident")
    static class RunbookCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Incident ID")
        String incidentId;

        @Override
        public Integer call() {
            System.out.println("Use within the interactive 'start' session: runbook " + incidentId);
            return 0;
        }
    }

    // ─── Status Command ───────────────────────────────────────────────────

    @Command(name = "status", description = "Show TraceIQ system status")
    static class StatusCommand implements Callable<Integer> {
        @Override
        public Integer call() {
            System.out.println("TraceIQ Status: Use within the interactive 'start' session.");
            return 0;
        }
    }

    // ─── Demo Command ─────────────────────────────────────────────────────

    @Command(name = "demo", description = "Run a built-in demo that simulates traces and anomalies")
    static class DemoCommand implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            System.out.println(BANNER);
            System.out.println("🎬 Starting TraceIQ DEMO MODE...\n");

            TraceIQEngine engine = new TraceIQEngine();
            engine.start();

            Runtime.getRuntime().addShutdownHook(new Thread(engine::shutdown));

            System.out.println("Sending simulated traces via TCP...");
            System.out.println("Watch for anomaly detection and runbook generation!\n");

            // Run the demo traffic generator
            DemoTrafficGenerator demo = new DemoTrafficGenerator();
            demo.run();

            // Wait for processing
            System.out.println("\nProcessing... (waiting 5s for analysis)");
            Thread.sleep(5000);

            // Print results
            List<Incident> incidents = engine.getIncidentStore().getRecent(5);
            System.out.printf("%n🚨 Detected %d incidents:%n%n", incidents.size());

            for (Incident i : incidents) {
                System.out.printf("[%s] %s — Z=%.1f%n", i.getSeverity(), i.getIncidentId(), i.getZScore());
                System.out.println("  " + i.getAnomalyDescription());
                if (i.getRunbook() != null) {
                    System.out.println("\n📋 RUNBOOK:");
                    System.out.println("─".repeat(60));
                    System.out.println(i.getRunbook());
                    System.out.println("─".repeat(60));
                }
                System.out.println();
            }

            engine.shutdown();
            return 0;
        }
    }

    // ─── ASCII Banner ─────────────────────────────────────────────────────

    static final String BANNER = """
            
             ████████╗██████╗  █████╗  ██████╗███████╗    ██╗ ██████╗
                ██╔══╝██╔══██╗██╔══██╗██╔════╝██╔════╝    ██║██╔═══██╗
                ██║   ██████╔╝███████║██║     █████╗      ██║██║   ██║
                ██║   ██╔══██╗██╔══██║██║     ██╔══╝      ██║██║▄▄ ██║
                ██║   ██║  ██║██║  ██║╚██████╗███████╗    ██║╚██████╔╝
                ╚═╝   ╚═╝  ╚═╝╚═╝  ╚═╝ ╚═════╝╚══════╝    ╚═╝ ╚══▀▀═╝
                
              AI-Powered Distributed Trace Analyzer | v1.0.0
              Java NIO + Z-Score + Vector Embeddings + LLM Agent
            """;
}
