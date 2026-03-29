package com.traceiq.agent;

import com.traceiq.model.Incident;
import com.traceiq.model.SimilarIncident;
import com.traceiq.model.Trace;

import java.util.List;

/**
 * Builds the prompt context sent to the LLM agent.
 *
 * WHY a dedicated ContextBuilder?
 * Prompt engineering is COMPLEX. The quality of the LLM's output depends entirely
 * on the quality of the input context. This class is responsible for crafting that context.
 * Separating it from LLMAgent lets you iterate on prompts without touching agent logic.
 *
 * WHAT MAKES A GOOD INCIDENT RESPONSE PROMPT?
 * 1. ROLE: Tell the LLM who it is ("You are an SRE expert...")
 * 2. CONTEXT: Give it all the facts (incident details, trace data, similar incidents)
 * 3. TOOLS: Tell it what it can investigate
 * 4. FORMAT: Tell it exactly how to structure the output
 * 5. CONSTRAINTS: Tell it what NOT to do (no hallucination, cite evidence)
 *
 * CHAIN-OF-THOUGHT PROMPTING:
 * "Think step by step" makes the LLM reason explicitly before concluding.
 * This dramatically improves accuracy for analytical tasks.
 * Research shows CoT prompting improves LLM reasoning by 40-60%.
 */
public class ContextBuilder {

    /**
     * Builds the system prompt — sets the LLM's persona and instructions.
     * This is sent once at the start of the conversation.
     */
    public String buildSystemPrompt() {
        return """
                You are TraceIQ, an expert Site Reliability Engineer (SRE) AI assistant \
                specializing in distributed systems incident investigation.
                
                Your role is to:
                1. Investigate incidents in distributed systems using the available tools
                2. Identify the ROOT CAUSE — not just symptoms
                3. Generate a clear, actionable runbook for on-call engineers
                
                INVESTIGATION APPROACH:
                - Always use get_trace_details first to understand the full picture
                - Check get_logs for error messages around the incident time
                - Check get_recent_deployments — recent deploys are the #1 cause of incidents
                - Check get_db_metrics if any database spans are slow
                - Think step by step before concluding
                
                RUNBOOK FORMAT — always structure your final response as:
                ## 🚨 Incident Summary
                [One paragraph: what happened, which services, severity]
                
                ## 🔍 Root Cause Analysis
                [Evidence-based explanation of WHY this happened. Cite tool outputs.]
                
                ## ⚡ Immediate Actions (Next 5 Minutes)
                1. [Specific action with exact command or UI step]
                2. [Specific action...]
                
                ## 🔧 Remediation Steps
                1. [Step-by-step fix with exact commands]
                
                ## 🛡️ Prevention
                [What to do to prevent recurrence]
                
                ## 📊 Similar Past Incidents
                [Reference any similar incidents provided in context]
                
                RULES:
                - Only state things you found evidence for in tool outputs
                - Never guess without data — say "I need to investigate X" and call the tool
                - Commands should be exact and copy-paste ready
                - Assume the engineer is being paged at 3am — be concise and clear
                """;
    }

    /**
     * Builds the initial user message with the incident details.
     * This is the "briefing" that kicks off the investigation.
     */
    public String buildIncidentPrompt(Incident incident, Trace trace,
                                       List<SimilarIncident> similarIncidents) {
        StringBuilder sb = new StringBuilder();

        sb.append("## New Incident Detected\n\n");
        sb.append("**Incident ID:** ").append(incident.getIncidentId()).append("\n");
        sb.append("**Severity:** ").append(incident.getSeverity()).append("\n");
        sb.append("**Detected At:** ").append(incident.getDetectedAt()).append("\n");
        sb.append("**Trace ID:** ").append(incident.getTraceId()).append("\n\n");

        sb.append("**Anomaly Description:**\n");
        sb.append(incident.getAnomalyDescription()).append("\n\n");

        sb.append("**Statistical Signal:**\n");
        sb.append(String.format("- Z-Score: %.2f (threshold: 3.0)\n", incident.getZScore()));
        sb.append(String.format("- Observed: %.2f | Baseline: %.2f\n",
                incident.getObservedValue(), incident.getBaselineValue()));
        sb.append("\n");

        sb.append("**Affected Services:**\n");
        for (String svc : incident.getAffectedServices()) {
            sb.append("- ").append(svc).append("\n");
        }
        sb.append("\n");

        if (trace != null) {
            sb.append("**Trace Summary:**\n");
            sb.append(String.format("- Total Duration: %.2fms\n", trace.getTotalDurationMillis()));
            sb.append(String.format("- Span Count: %d | Error Count: %d\n",
                    trace.getSpanCount(), trace.getErrorCount()));

            trace.getSlowestSpan().ifPresent(s ->
                sb.append(String.format("- Slowest Span: %s (%s) — %.2fms\n",
                        s.getOperationName(), s.getServiceName(), s.getDurationMillis()))
            );
            sb.append("\n");
        }

        if (!similarIncidents.isEmpty()) {
            sb.append("**Similar Past Incidents Found:**\n");
            for (SimilarIncident si : similarIncidents) {
                sb.append(String.format("- [%s] (similarity: %s): %s\n",
                        si.incidentId(), si.getSimilarityPercent(), si.description()));
                if (si.resolution() != null && !si.resolution().equals("Unresolved")) {
                    sb.append(String.format("  Resolution: %s (took %s)\n",
                            si.resolution(), si.resolutionTime()));
                }
            }
            sb.append("\n");
        }

        sb.append("Please investigate this incident thoroughly using the available tools, ");
        sb.append("then generate a complete runbook for the on-call engineer. ");
        sb.append("Think step by step.");

        return sb.toString();
    }
}
