package com.traceiq.model;

/**
 * Represents a past incident that is "similar" to the current one.
 * Found by the Pattern Engine using cosine similarity on embeddings.
 *
 * WHY do we need this?
 * "We've seen this before" is the most powerful phrase in incident response.
 * If payment-service latency spike at 2am on Fridays is always caused by
 * a batch job conflicting with traffic, the LLM agent can say EXACTLY that
 * in the runbook instead of guessing.
 *
 * This is Retrieval-Augmented Generation (RAG) applied to incident management.
 * Instead of the LLM hallucinating causes, we GROUND it with real past data.
 */
public record SimilarIncident(
        /** The past incident ID */
        String incidentId,

        /** How similar (0.0 = unrelated, 1.0 = identical). Cosine similarity score. */
        double similarityScore,

        /** Brief description of what the past incident was */
        String description,

        /** How was it resolved? This becomes key input to the runbook. */
        String resolution,

        /** How long did it take to resolve? Helps set expectations. */
        String resolutionTime
) {
    /**
     * Java 17 record — a compact way to write an immutable data class.
     * Compiler auto-generates: constructor, getters, equals, hashCode, toString.
     *
     * WHY record here vs full class?
     * SimilarIncident is a VALUE OBJECT — it just holds data, no behavior.
     * Records are perfect for this. Regular classes are for objects with behavior.
     * Interviewers love when you explain this trade-off.
     */

    /** Is this similarity score high enough to be meaningful? */
    public boolean isHighConfidence() {
        return similarityScore >= 0.85;
    }

    /** Human-readable similarity percentage */
    public String getSimilarityPercent() {
        return String.format("%.1f%%", similarityScore * 100);
    }
}
