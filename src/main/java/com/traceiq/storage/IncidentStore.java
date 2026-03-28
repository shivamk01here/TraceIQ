package com.traceiq.storage;

import com.traceiq.model.Incident;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory incident store — stores all detected incidents.
 *
 * WHY in-memory vs a real database?
 * For a portfolio project: keeps the demo self-contained (no Postgres setup needed).
 * For learning: teaches you the in-memory data structure design BEFORE adding persistence.
 * For production: you'd add a @Repository layer pointing to PostgreSQL or DynamoDB.
 * The interface stays the same — only the implementation changes. That's clean design.
 *
 * THREAD SAFETY:
 * ConcurrentHashMap for incident lookup by ID.
 * CopyOnWriteArrayList for ordered incident list.
 * WHY CopyOnWriteArrayList? Reads dominate (dashboard queries, LLM context building).
 * Writes are infrequent (a new incident every few minutes max).
 * CopyOnWriteArrayList = zero locking on reads (snapshot copy on write).
 */
public class IncidentStore {

    private static final Logger log = LoggerFactory.getLogger(IncidentStore.class);

    /** Fast lookup by incident ID */
    private final ConcurrentHashMap<String, Incident> byId = new ConcurrentHashMap<>();

    /**
     * Ordered list of all incidents, newest first.
     * CopyOnWriteArrayList: thread-safe, optimized for read-heavy access.
     */
    private final CopyOnWriteArrayList<Incident> ordered = new CopyOnWriteArrayList<>();

    private static final int MAX_INCIDENTS = 10_000; // Prevent unbounded growth

    /**
     * Saves a new incident.
     * Idempotent: if incidentId already exists, update it.
     */
    public void save(Incident incident) {
        if (ordered.size() >= MAX_INCIDENTS) {
            log.warn("IncidentStore at capacity ({}). Consider persistence.", MAX_INCIDENTS);
            // In production: flush to database here
        }

        byId.put(incident.getIncidentId(), incident);
        ordered.add(0, incident); // Add to front = newest first order

        log.debug("Saved incident: {}", incident.getIncidentId());
    }

    /** Retrieves an incident by its ID. */
    public Optional<Incident> findById(String incidentId) {
        return Optional.ofNullable(byId.get(incidentId));
    }

    /** Returns the N most recent incidents. */
    public List<Incident> getRecent(int limit) {
        return ordered.stream().limit(limit).toList();
    }

    /** Returns all incidents for a specific service. */
    public List<Incident> findByService(String serviceName) {
        return ordered.stream()
                .filter(i -> i.getAffectedServices().contains(serviceName))
                .toList();
    }

    /** Returns all incidents with severity >= given level. */
    public List<Incident> findBySeverityOrAbove(Incident.Severity minSeverity) {
        return ordered.stream()
                .filter(i -> i.getSeverity().ordinal() >= minSeverity.ordinal())
                .toList();
    }

    /** Returns incidents that have runbooks (completed LLM processing). */
    public List<Incident> findWithRunbooks() {
        return ordered.stream()
                .filter(i -> i.getRunbook() != null && !i.getRunbook().isEmpty())
                .toList();
    }

    public int getCount() { return byId.size(); }

    public List<Incident> getAll() { return new ArrayList<>(ordered); }
}
