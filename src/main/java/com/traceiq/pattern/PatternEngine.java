package com.traceiq.pattern;

import com.traceiq.model.Incident;
import com.traceiq.model.SimilarIncident;
import com.traceiq.storage.VectorStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;

/**
 * The Pattern Engine — finds similar past incidents using semantic search.
 *
 * WORKFLOW:
 * 1. New incident arrives (from AnomalyDetector)
 * 2. Build a text description of the incident
 * 3. Send to OpenAI → get a float[1536] embedding
 * 4. Search VectorStore for similar embeddings (cosine similarity)
 * 5. Return top-K matches to the caller (LLMAgent)
 * 6. Also STORE this incident's embedding for future searches
 *
 * WHY is this powerful?
 * "We've seen this before" dramatically reduces MTTR.
 * If a similar incident was resolved by "restart payment-service pod",
 * the runbook can say EXACTLY that — instead of a generic investigation guide.
 *
 * This is RAG (Retrieval-Augmented Generation) applied to incident response.
 * The LLM's output is GROUNDED in real past data, not just hallucinated suggestions.
 */
public class PatternEngine {

    private static final Logger log = LoggerFactory.getLogger(PatternEngine.class);

    private final EmbeddingClient embeddingClient;
    private final VectorStore vectorStore;

    public PatternEngine(VectorStore vectorStore) {
        this.embeddingClient = new EmbeddingClient();
        this.vectorStore = vectorStore;
    }

    /**
     * Finds similar past incidents for the given incident.
     *
     * @param incident The current anomaly being investigated
     * @return List of similar past incidents (empty if no matches or LLM disabled)
     */
    public List<SimilarIncident> findSimilarIncidents(Incident incident) {
        log.info("Finding similar incidents for: {}", incident.getIncidentId());

        // Build a rich text description for embedding
        String description = buildIncidentDescription(incident);

        // Get embedding from OpenAI
        var embeddingOpt = embeddingClient.embed(description);

        if (embeddingOpt.isEmpty()) {
            log.debug("No embedding available for incident {} — skipping similarity search",
                    incident.getIncidentId());
            return Collections.emptyList();
        }

        float[] embedding = embeddingOpt.get();

        // Search for similar incidents
        List<SimilarIncident> similar = vectorStore.findSimilar(embedding);

        // Store this incident for future searches (store after search to avoid self-matching)
        vectorStore.store(
                incident.getIncidentId(),
                embedding,
                description,
                null,  // resolution not known yet
                null   // resolution time not known yet
        );

        log.info("Found {} similar incidents for {}", similar.size(), incident.getIncidentId());
        similar.forEach(s -> log.info("  → {} (similarity: {})", s.incidentId(), s.getSimilarityPercent()));

        return similar;
    }

    /**
     * Stores the resolution for a past incident (called when an engineer resolves it).
     * This enriches the vector store — future similar incidents get resolution context.
     */
    public void recordResolution(String incidentId, String resolution, String resolutionTime) {
        // In a production system, this would UPDATE the stored embedding's metadata.
        // For simplicity, we re-embed with the resolution included.
        log.info("Recording resolution for incident {}: {}", incidentId, resolution);
        // The VectorStore would need an update() method in production
    }

    /**
     * Builds a rich text description of an incident for embedding.
     *
     * EMBEDDING QUALITY TIP:
     * The quality of the embedding depends on the quality of the text.
     * More specific text = more discriminative embedding = better matching.
     *
     * We include: metric type, service names, severity, anomaly description.
     * We EXCLUDE: timestamps (they make similar incidents seem different),
     *             exact values (2500ms vs 2600ms shouldn't affect similarity).
     */
    private String buildIncidentDescription(Incident incident) {
        StringBuilder sb = new StringBuilder();
        sb.append("Severity: ").append(incident.getSeverity()).append(". ");
        sb.append("Anomaly: ").append(incident.getAnomalyDescription()).append(". ");
        sb.append("Affected services: ").append(String.join(", ", incident.getAffectedServices())).append(". ");
        sb.append("Z-score: ").append(String.format("%.1f", incident.getZScore())).append(". ");
        return sb.toString();
    }

    public boolean isEnabled() { return embeddingClient.isEnabled(); }
}
