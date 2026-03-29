package com.traceiq;

import com.traceiq.cli.TraceIQCLI;
import picocli.CommandLine;

/**
 * Entry point for TraceIQ.
 *
 * Hands off to PicoCLI which routes to the appropriate subcommand.
 * Clean separation: Main just bootstraps, CLI handles everything else.
 *
 * Run modes:
 *   java -jar traceiq.jar start          → Start server + interactive REPL
 *   java -jar traceiq.jar demo           → Run built-in demo
 *   java -jar traceiq.jar --help         → Show help
 */
public class Main {
    public static void main(String[] args) {
        int exitCode = new CommandLine(new TraceIQCLI()).execute(args);
        System.exit(exitCode);
    }
}
