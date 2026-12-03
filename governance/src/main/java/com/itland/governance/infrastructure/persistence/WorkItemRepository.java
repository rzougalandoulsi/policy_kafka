package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.request.WorkItem;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Durable work queue. A worker claims rows for a bounded time; a claim that expires (the worker died) makes the row
 * available again, so work committed with a request is never lost with the process that accepted it.
 */
@Repository
public class WorkItemRepository {

  private final JdbcClient jdbc;
  private Json json; // not final: referenced from row-mapper field initializers

  public WorkItemRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private final RowMapper<WorkItem> mapper = (rs, i) -> new WorkItem(
      rs.getString("id"), rs.getString("deduplication_key"), rs.getString("request_id"), WorkItem.Type.valueOf(rs.getString("work_type")),
      json.readMap(rs.getString("subject_ref")), WorkItem.Status.valueOf(rs.getString("status")), Jdbc.instant(rs, "available_at"),
      rs.getInt("attempt_count"), rs.getString("last_error_code"), Jdbc.instant(rs, "created_at"));

  /** Schedules the work once per deduplication key; scheduling it again is a no-op. Call inside the owning transaction. */
  public void enqueue(String deduplicationKey, String requestId, WorkItem.Type type, Map<String, Object> subject, Instant now) {
    jdbc.sql("""
        INSERT INTO governance_work_item (id, deduplication_key, request_id, work_type, subject_ref, status, available_at, created_at, updated_at)
        VALUES (:id, :key, :request, :type, cast(:subject as jsonb), 'READY', :now, :now, :now)
        ON CONFLICT (deduplication_key) DO NOTHING
        """)
        .param("id", "work-" + UUID.randomUUID()).param("key", deduplicationKey).param("request", requestId).param("type", type.name())
        .param("subject", json.write(subject)).param("now", Jdbc.ts(now)).update();
  }

  /**
   * Claims due work, oldest first, and work whose claim expired. Rows claimed by another worker are skipped, and so is
   * an item that has an earlier unfinished item of the same request.
   */
  public List<WorkItem> claim(String owner, int limit, Duration claimFor, Instant now) {
    return jdbc.sql("""
        UPDATE governance_work_item w SET status = 'RUNNING', claim_owner = :owner, claim_expires_at = :until,
          attempt_count = attempt_count + 1, updated_at = :now
        WHERE w.id IN (
          SELECT c.id FROM governance_work_item c
          WHERE ((c.status IN ('READY', 'RETRY') AND c.available_at <= :now) OR (c.status = 'RUNNING' AND c.claim_expires_at <= :now))
            -- Work of one request runs in the order it was scheduled: an earlier item still open holds the later ones back.
            AND NOT EXISTS (SELECT 1 FROM governance_work_item e
                            WHERE e.request_id = c.request_id AND e.status IN ('READY', 'RETRY', 'RUNNING')
                              AND (e.created_at, e.id) < (c.created_at, c.id))
          ORDER BY c.available_at, c.created_at
          LIMIT :limit
          FOR UPDATE SKIP LOCKED)
        RETURNING w.*
        """)
        .param("owner", owner).param("until", Jdbc.ts(now.plus(claimFor))).param("now", Jdbc.ts(now)).param("limit", limit)
        .query(mapper).list();
  }

  public void done(String id, Instant now) {
    jdbc.sql("UPDATE governance_work_item SET status = 'DONE', claim_owner = NULL, claim_expires_at = NULL, updated_at = :now WHERE id = :id")
        .param("now", Jdbc.ts(now)).param("id", id).update();
  }

  public void retry(String id, Instant availableAt, String errorCode, String error, Instant now) {
    finish(id, "RETRY", availableAt, errorCode, error, now);
  }

  /** Stops retrying: an operator has to look at it. The row stays visible with its last error. */
  public void block(String id, String errorCode, String error, Instant now) {
    finish(id, "BLOCKED", now, errorCode, error, now);
  }

  private void finish(String id, String status, Instant availableAt, String errorCode, String error, Instant now) {
    jdbc.sql("""
        UPDATE governance_work_item SET status = :s, available_at = :at, claim_owner = NULL, claim_expires_at = NULL,
          last_error_code = :code, last_error = :error, updated_at = :now WHERE id = :id
        """)
        .param("s", status).param("at", Jdbc.ts(availableAt)).param("code", errorCode)
        .param("error", error == null ? null : error.substring(0, Math.min(error.length(), 2000))).param("now", Jdbc.ts(now)).param("id", id).update();
  }

  public List<WorkItem> findByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM governance_work_item WHERE request_id = :r ORDER BY created_at, id").param("r", requestId).query(mapper).list();
  }

  /** Items waiting to run: ready or scheduled for a retry. */
  public long countPending() {
    return jdbc.sql("SELECT count(*) FROM governance_work_item WHERE status IN ('READY', 'RETRY')").query(Long.class).single();
  }

  /** Seconds the oldest due item (ready, retry, or running) has been waiting since it became available; 0 when none. */
  public long oldestDueAgeSeconds(Instant now) {
    return jdbc.sql("""
        SELECT coalesce(extract(epoch FROM (:now - min(available_at))), 0)::bigint FROM governance_work_item
        WHERE status IN ('READY', 'RETRY', 'RUNNING') AND available_at <= :now
        """).param("now", Jdbc.ts(now)).query(Long.class).single();
  }

  public long countByStatus(WorkItem.Status status) {
    return jdbc.sql("SELECT count(*) FROM governance_work_item WHERE status = :s").param("s", status.name()).query(Long.class).single();
  }
}
