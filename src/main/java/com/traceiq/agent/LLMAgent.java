package com.traceiq.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceiq.collector.SpanParser;
import com.traceiq.model.Incident;
import com.traceiq.model.SimilarIncident;
import com.traceiq.model.Trace;
import com.traceiq.storage.IncidentStore;
import com.traceiq.storage.TraceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * The LLM Agent — the brain of TraceIQ's incident investigation.
 *
 * WHAT IS AN AGENTIC LOOP?
 * Unlike a simple LLM call (question → answer), an agent runs a LOOP:
 *
 *   while (not done) {
 *     response = llm.chat(conversation_history)
 *     if (response is tool call) {
 *       result = execute_tool(response.toolName, response.args)
 *       add tool_result to conversation_history
 *       // loop again — LLM sees the result and decides next step
 *     } else {
 *       // LLM gave a final text answer — done!
 *       return response.text
 *     }
 *   }
 *
 * The LLM DRIVES the investigation. It decides:
 * - Which tools to call
 * - In what order
 * - When it has enough information to conclude
 *
 * This is called "ReAct" (Reasoning + Acting) — the foundational pattern for LLM agents.
 * Used by: LangChain, LlamaIndex, AutoGPT, Claude Computer Use, GitHub Copilot Workspace.
 *
 * GRACEFUL DEGRADATION:
 * If LLM is unavailable (no API key, network error, quota exceeded):
 * → Generate a TEMPLATE runbook using available data (no LLM needed)
 * → Mark it as "auto-generated" so engineers know it's not AI-analyzed
 * → System stays functional — engineers get SOMETHING instead of nothing
 *
 * "Design for failure" is a senior engineer mindset. Everything WILL fail eventually.
 */
public class LLMAgent {

    private static final Logger log = LoggerFactory.getLogger(LLMAgent.class);

    // Max tool calls per incident investigation — prevents infinite loops
    // If LLM keeps calling tools without concluding, something is wrong.
    private static final int MAX_TOOL_CALLS = 8;

    private final LLMClient llmClient;
    private final ToolRegistry toolRegistry;
    private final ContextBuilder contextBuilder;
    private final TraceStore traceStore;
    private final IncidentStore incidentStore;
    private final ObjectMapper mapper;

    public LLMAgent(TraceStore traceStore, IncidentStore incidentStore) {
        this.traceStore = traceStore;
        this.incidentStore = incidentStore;
        this.llmClient = new LLMClient();
        this.toolRegistry = new ToolRegistry(traceStore, incidentStore);
        this.contextBuilder = new ContextBuilder();
        this.mapper = SpanParser.getMapper();
    }

    /**
     * Main entry point — investigates an incident and generates a runbook.
     *
     * Steps:
     * 1. Retrieve the trace that triggered this incident
     * 2. Get similar past incidents (from PatternEngine, passed as arg)
     * 3. Build the initial prompt context
     * 4. Run the agentic tool-calling loop
     * 5. Store the runbook in the incident
     */
    public String investigate(Incident incident, List<SimilarIncident> similarIncidents) {
        log.info("🤖 Agent starting investigation for incident: {}", incident.getIncidentId());
        incident.setStatus(Incident.IncidentStatus.INVESTIGATING);

        // Retrieve the source trace for rich context
        Trace trace = traceStore.findById(incident.getTraceId()).orElse(null);

        // If LLM is unavailable, fall back to template runbook immediately
        if (!llmClient.isEnabled()) {
            log.warn("LLM disabled — generating template runbook for {}", incident.getIncidentId());
            String runbook = generateTemplateRunbook(incident, trace, similarIncidents);
            storeRunbook(incident, runbook);
            return runbook;
        }

        // ─── Start the agentic loop ────────────────────────────────────────

        // Conversation history — this is what gets sent to the LLM on each iteration
        // It grows as tools are called: system → user → assistant → tool_result → assistant...
        List<Map<String, Object>> conversation = new ArrayList<>();

        // Message 1: System prompt (persona + instructions)
        conversation.add(Map.of(
            "role", "system",
            "content", contextBuilder.buildSystemPrompt()
        ));

        // Message 2: User message with incident details
        conversation.add(Map.of(
            "role", "user",
            "content", contextBuilder.buildIncidentPrompt(incident, trace, similarIncidents)
        ));

        List<Map<String, Object>> toolDefinitions = toolRegistry.getToolDefinitions();
        int toolCallCount = 0;
        String finalRunbook = null;

        // The agent loop
        while (toolCallCount < MAX_TOOL_CALLS) {
            log.debug("Agent loop iteration {} for incident {}", toolCallCount + 1, incident.getIncidentId());

            // Call the LLM
            Optional<LLMClient.LLMResponse> responseOpt = llmClient.chat(conversation, toolDefinitions);

            if (responseOpt.isEmpty()) {
                log.warn("LLM returned empty response — falling back to template runbook");
                finalRunbook = generateTemplateRunbook(incident, trace, similarIncidents);
                break;
            }

            LLMClient.LLMResponse response = responseOpt.get();

            if (response instanceof LLMClient.LLMResponse.Text textResponse) {
                // ─── LLM is DONE — it generated the final runbook ─────────
                finalRunbook = textResponse.content();
                log.info("✅ Agent completed investigation after {} tool calls", toolCallCount);
                break;

            } else if (response instanceof LLMClient.LLMResponse.ToolCall toolCall) {
                // ─── LLM wants to call a tool ─────────────────────────────
                toolCallCount++;

                // Step 1: Add the assistant's tool_call message to history
                // (OpenAI requires this to maintain conversation coherence)
                try {
                    Map<String, Object> assistantMsg = mapper.readValue(
                            toolCall.rawAssistantMessage(), Map.class);
                    conversation.add(assistantMsg);
                } catch (Exception e) {
                    log.warn("Failed to parse assistant message, using simplified version");
                    conversation.add(Map.of("role", "assistant", "content", ""));
                }

                // Step 2: Execute the tool
                String toolResult = toolRegistry.executeTool(toolCall.toolName(), toolCall.arguments());
                log.info("Tool {} returned {} chars", toolCall.toolName(), toolResult.length());

                // Step 3: Add tool result to conversation history
                // role="tool" is specific to OpenAI tool calling protocol
                conversation.add(Map.of(
                    "role", "tool",
                    "tool_call_id", toolCall.toolCallId(),
                    "content", toolResult
                ));

                // Loop again — LLM sees the result and decides next step
            }
        }

        if (finalRunbook == null) {
            log.warn("Agent hit max tool calls ({}) without concluding — using template", MAX_TOOL_CALLS);
            finalRunbook = generateTemplateRunbook(incident, trace, similarIncidents);
        }

        storeRunbook(incident, finalRunbook);
        return finalRunbook;
    }

    private void storeRunbook(Incident incident, String runbook) {
        incident.setRunbook(runbook);
        incident.setStatus(Incident.IncidentStatus.RUNBOOK_READY);
        incidentStore.save(incident);
        log.info("📋 Runbook stored for incident: {} ({} chars)", incident.getIncidentId(), runbook.length());
    }

    /**
     * Fallback template runbook — generated purely from available data, no LLM needed.
     *
     * WHY have a fallback?
     * "Graceful degradation" — if OpenAI is down during a production incident,
     * you STILL need to give engineers SOMETHING. A template with known facts
     * is infinitely better than "AI unavailable, please check back later."
     *
     * This also makes TraceIQ valuable even without an API key — great for demos.
     */
    private String generateTemplateRunbook(Incident incident, Trace trace,
                                            List<SimilarIncident> similarIncidents) {
        StringBuilder sb = new StringBuilder();

        sb.append("## 🚨 Incident Summary\n");
        sb.append(String.format("**Incident %s** detected at %s\n",
                incident.getIncidentId(), incident.getDetectedAt()));
        sb.append(String.format("**Severity:** %s | **Z-Score:** %.2f\n\n",
                incident.getSeverity(), incident.getZScore()));
        sb.append(incident.getAnomalyDescription()).append("\n\n");

        sb.append("## 🔍 Affected Services\n");
        incident.getAffectedServices().forEach(s -> sb.append("- ").append(s).append("\n"));
        sb.append("\n");

        if (trace != null) {
            sb.append("## 📊 Trace Details\n");
            sb.append(String.format("- Trace ID: `%s`\n", trace.getTraceId()));
            sb.append(String.format("- Duration: %.2fms | Spans: %d | Errors: %d\n\n",
                    trace.getTotalDurationMillis(), trace.getSpanCount(), trace.getErrorCount()));

            trace.getSlowestSpan().ifPresent(s -> {
                sb.append(String.format("- **Slowest Span:** `%s` in `%s` (%.2fms)\n\n",
                        s.getOperationName(), s.getServiceName(), s.getDurationMillis()));
            });
        }

        sb.append("## ⚡ Immediate Actions\n");
        sb.append("1. Check service health dashboard for affected services\n");
        sb.append("2. Review recent deployments in the last 1 hour\n");
        sb.append("3. Check infrastructure metrics (CPU, memory, connections)\n");
        sb.append("4. Review error logs for the affected services\n\n");

        sb.append("## 🔧 Investigation Commands\n");
        sb.append("```bash\n");
        for (String svc : incident.getAffectedServices()) {
            sb.append(String.format("# Check %s logs\n", svc));
            sb.append(String.format("kubectl logs -l app=%s --since=15m | grep -i error\n\n", svc));
        }
        sb.append("# Check recent deployments\n");
        sb.append("kubectl rollout history deployment/\n");
        sb.append("```\n\n");

        if (!similarIncidents.isEmpty()) {
            sb.append("## 📚 Similar Past Incidents\n");
            for (SimilarIncident si : similarIncidents) {
                sb.append(String.format("**%s** (%.0f%% similar): %s\n",
                        si.incidentId(), si.similarityScore() * 100, si.description()));
                sb.append(String.format("→ Resolved by: %s\n\n", si.resolution()));
            }
        }

        sb.append("\n> ⚠️ *This is a template runbook (AI investigation unavailable). ");
        sb.append("Set OPENAI_API_KEY for AI-powered root cause analysis.*\n");

        return sb.toString();
    }
}
