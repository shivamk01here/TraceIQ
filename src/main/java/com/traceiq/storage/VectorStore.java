package com.traceiq.storage;

import com.traceiq.config.AppConfig;
import com.traceiq.model.SimilarIncident;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory vector store for incident embeddings.
 *
 * WHAT IS A VECTOR STORE?
 * When we convert an incident description to an embedding (a float[] of 1536 numbers),
 * we need to store it AND be able to find "nearest neighbors" — embeddings that are
 * mathematically close (similar meaning).
 *
 * ANALOGY: Imagine a library where every book has coordinates on a giant map.
 * Books about cricket are near each other. Books about cooking are in another cluster.
 * "Find similar books" = "find books with similar coordinates" = cosine similarity.
 *
 * COSINE SIMILARITY:
 * Measures the ANGLE between two vectors (ignores magnitude, cares about direction).
 * cos(θ) = (A · B) / (|A| × |B|)
 * Value range: -1 (opposite) to 0 (unrelated) to 1 (identical)
 *
 * WHY cosine vs Euclidean distance?
 * Euclidean measures raw distance. Cosine measures semantic similarity.
 * Two incident descriptions might have different lengths but same meaning.
 * Cosine handles this correctly; Euclidean would consider them "far apart".
 *
 * PRODUCTION NOTE: This in-memory store is O(n) per query (linear scan).
 * Real systems use FAISS (Facebook AI Similarity Search), Pinecone, Chroma, Weaviate.
 * They use HNSW (Hierarchical Navigable Small Worlds) for O(log n) approximate search.
 * For this project, O(n) is fine up to ~10,000 incidents.
 */
public class VectorStore {

    private static final Logger log = LoggerFactory.getLogger(VectorStore.class);

    /**
     * Stores: incidentId → (embedding vector, incident metadata)
     * ConcurrentHashMap: reads during similarity search + writes during ingestion
     */
    private final ConcurrentHashMap<String, StoredEmbedding> store = new ConcurrentHashMap<>();

    private final int maxSize;
    private final double similarityThreshold;
    private final int topK;

    public VectorStore() {
        AppConfig config = AppConfig.getInstance();
        this.maxSize = config.getVectorStoreMax();
        this.similarityThreshold = config.getSimilarityThreshold();
        this.topK = config.getTopKSimilar();
    }

    /**
     * Stores an incident embedding in the vector store.
     *
     * @param incidentId Unique incident identifier
     * @param embedding The float[] embedding from OpenAI text-embedding-3-small
     * @param description Human-readable description of the incident
     * @param resolution How the incident was resolved (null if unresolved)
     * @param resolutionTime How long resolution took
     */
    public void store(String incidentId, float[] embedding, String description,
                      String resolution, String resolutionTime) {
        if (store.size() >= maxSize) {
            // Simple eviction: remove a random entry. 
            // Production: use LRU cache or evict oldest.
            String keyToRemove = store.keys().nextElement();
            store.remove(keyToRemove);
            log.debug("VectorStore at capacity, evicted: {}", keyToRemove);
        }

        store.put(incidentId, new StoredEmbedding(incidentId, embedding, description, resolution, resolutionTime));
        log.debug("Stored embedding for incident: {} (store size: {})", incidentId, store.size());
    }

    /**
     * Finds the top-K most similar past incidents to the query embedding.
     *
     * Algorithm: Brute-force cosine similarity scan.
     * 1. Compute cosine similarity between query and EVERY stored embedding
     * 2. Sort by similarity descending
     * 3. Return top-K above threshold
     *
     * This is O(n × d) where n=num incidents, d=embedding dimensions (1536).
     * For n=1000: 1.5M multiplications. Fast enough for this scale.
     *
     * @param queryEmbedding The embedding of the current incident to match
     * @return List of similar incidents, sorted by similarity (highest first)
     */
    public List<SimilarIncident> findSimilar(float[] queryEmbedding) {
        if (store.isEmpty()) {
            log.debug("VectorStore is empty — no similar incidents to find");
            return Collections.emptyList();
        }

        // Calculate similarity against all stored embeddings
        List<ScoredIncident> scored = new ArrayList<>();

        for (StoredEmbedding stored : store.values()) {
            double similarity = cosineSimilarity(queryEmbedding, stored.embedding);
            if (similarity >= similarityThreshold) {
                scored.add(new ScoredIncident(stored, similarity));
            }
        }

        // Sort by similarity descending, take top-K
        scored.sort(Comparator.comparingDouble(ScoredIncident::score).reversed());

        return scored.stream()
                .limit(topK)
                .map(s -> new SimilarIncident(
                        s.embedding.incidentId,
                        s.score,
                        s.embedding.description,
                        s.embedding.resolution != null ? s.embedding.resolution : "Unresolved",
                        s.embedding.resolutionTime != null ? s.embedding.resolutionTime : "Unknown"
                ))
                .toList();
    }

    /**
     * Cosine similarity between two vectors.
     *
     * cos(θ) = (Σ Ai×Bi) / sqrt(Σ Ai²) × sqrt(Σ Bi²)
     *        = dot product / (magnitude_A × magnitude_B)
     *
     * Normalized embeddings (like OpenAI's) have magnitude=1,
     * so this simplifies to just the dot product!
     * We compute full form here for correctness with any embeddings.
     */
    public static double cosineSimilarity(float[] a, float[] b) {
        if (a.length != b.length) {
            throw new IllegalArgumentException("Embedding dimensions must match: " + a.length + " vs " + b.length);
        }

        double dotProduct = 0.0;
        double magnitudeA = 0.0;
        double magnitudeB = 0.0;

        for (int i = 0; i < a.length; i++) {
            dotProduct += (double) a[i] * b[i];
            magnitudeA += (double) a[i] * a[i];
            magnitudeB += (double) b[i] * b[i];
        }

        double denominator = Math.sqrt(magnitudeA) * Math.sqrt(magnitudeB);
        if (denominator < 1e-10) return 0.0; // Prevent division by near-zero

        return dotProduct / denominator;
    }

    public int size() { return store.size(); }

    // ─── Inner classes ────────────────────────────────────────────────────

    /** Container for a stored embedding with its metadata */
    private record StoredEmbedding(
            String incidentId,
            float[] embedding,
            String description,
            String resolution,
            String resolutionTime
    ) {}

    /** Used internally during similarity search */
    private record ScoredIncident(StoredEmbedding embedding, double score) {}
}
