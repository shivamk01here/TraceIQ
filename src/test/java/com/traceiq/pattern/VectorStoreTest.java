package com.traceiq.pattern;

import com.traceiq.model.SimilarIncident;
import com.traceiq.storage.VectorStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("VectorStore Tests")
class VectorStoreTest {

    private VectorStore store;

    @BeforeEach
    void setUp() {
        store = new VectorStore();
    }

    private float[] vector(float... values) { return values; }

    @Test
    @DisplayName("Cosine similarity of identical vectors is 1.0")
    void identicalVectorsSimilarityOne() {
        float[] a = {0.5f, 0.5f, 0.5f, 0.5f};
        float[] b = {0.5f, 0.5f, 0.5f, 0.5f};
        assertEquals(1.0, VectorStore.cosineSimilarity(a, b), 0.0001);
    }

    @Test
    @DisplayName("Cosine similarity of orthogonal vectors is 0.0")
    void orthogonalVectorsSimilarityZero() {
        float[] a = {1.0f, 0.0f};
        float[] b = {0.0f, 1.0f};
        assertEquals(0.0, VectorStore.cosineSimilarity(a, b), 0.0001);
    }

    @Test
    @DisplayName("Most similar stored incident is returned first")
    void returnsMostSimilarFirst() {
        // Store two incidents: one very similar, one unrelated
        float[] stored1 = {0.9f, 0.1f, 0.0f};  // similar to query
        float[] stored2 = {0.0f, 0.1f, 0.9f};  // different from query

        store.store("INC-001", stored1, "Payment service timeout", "Restarted pod", "5min");
        store.store("INC-002", stored2, "Nginx config reload delay", "Reverted config", "2min");

        float[] query = {0.85f, 0.15f, 0.0f};  // very close to stored1
        List<SimilarIncident> results = store.findSimilar(query);

        assertFalse(results.isEmpty());
        assertEquals("INC-001", results.get(0).incidentId(),
                "Most similar incident should be returned first");
    }

    @Test
    @DisplayName("Empty store returns empty list")
    void emptyStoreReturnsEmpty() {
        float[] query = {0.5f, 0.5f};
        List<SimilarIncident> results = store.findSimilar(query);
        assertTrue(results.isEmpty());
    }

    @Test
    @DisplayName("Store size increments correctly")
    void storeSizeIncrements() {
        assertEquals(0, store.size());
        store.store("I1", new float[]{0.5f, 0.5f}, "desc", "fix", "5min");
        assertEquals(1, store.size());
        store.store("I2", new float[]{0.3f, 0.7f}, "desc2", "fix2", "3min");
        assertEquals(2, store.size());
    }
}
