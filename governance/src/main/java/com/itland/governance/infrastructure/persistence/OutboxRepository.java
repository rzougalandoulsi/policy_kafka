package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Repository
public class OutboxRepository {

  public record OutboxMessage(String id, String topic, String key, String recordType, String payloadJson, Map<String, Object> headers,
                              String requestId, int attempts) {}

  private final JdbcClient jdbc;
  private Json json; // not final: referenced from row-mapper field initializers

  public OutboxRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private final RowMapper<OutboxMessage> mapper = (rs, i) -> new OutboxMessage(rs.getString("id"), rs.getString("topic"), rs.getString("message_key"),
      rs.getString("record_type"), rs.getString("payload"), json.readMap(rs.getString("headers")), rs.getString("request_id"), rs.getInt("attempts"));

  /**
   * Stores a command for publication. {@code messageId} is the identity the receiver deduplicates on and stays the same
   * across publication retries; the sequence gives the intended publication order within {@code key} (the team).
   */
  public void enqueue(String id, String messageId, String topic, String key, String recordType, String payloadJson, Map<String, String> headers, String requestId, Instant now) {
    jdbc.sql("""
        INSERT INTO kafka_outbox (id, message_id, topic, message_key, aggregate_key, record_type, payload, payload_digest, headers, request_id, status, attempts, next_attempt_at, created_at)
        VALUES (:id, :message, :topic, :key, :key, :type, cast(:payload as jsonb), :digest, cast(:headers as jsonb), :request, 'PENDING', 0, :now, :now)
        """)
        .param("id", id).param("message", messageId).param("topic", topic).param("key", key).param("type", recordType).param("payload", payloadJson)
        .param("digest", com.itland.platform.contracts.Digests.sha256(payloadJson))
        .param("headers", json.write(headers)).param("request", requestId).param("now", Jdbc.ts(now)).update();
  }

  /**
   * Claims due messages with SKIP LOCKED so several relays can run safely. Must run inside a transaction. A message is
   * only claimable when no earlier message of the same team is still pending (being retried, or held by another relay),
   * and when no earlier command of the same request is blocked: a team's commands leave in the order they were stored.
   */
  public List<OutboxMessage> claimDue(Instant now, int limit) {
    return jdbc.sql("""
        SELECT * FROM kafka_outbox o WHERE o.status = 'PENDING' AND o.next_attempt_at <= :now
          AND NOT EXISTS (SELECT 1 FROM kafka_outbox e WHERE e.aggregate_key = o.aggregate_key AND e.aggregate_sequence < o.aggregate_sequence
                          AND (e.status = 'PENDING' OR (e.status = 'BLOCKED' AND e.request_id = o.request_id)))
        ORDER BY o.aggregate_sequence LIMIT :l FOR UPDATE SKIP LOCKED
        """)
        .param("now", Jdbc.ts(now)).param("l", limit).query(mapper).list();
  }

  public void markPublished(String id, Instant now) {
    jdbc.sql("UPDATE kafka_outbox SET status = 'PUBLISHED', published_at = :now, last_error = NULL WHERE id = :id").param("now", Jdbc.ts(now)).param("id", id).update();
  }

  public void markRetry(String id, Instant nextAttempt, String error) {
    jdbc.sql("UPDATE kafka_outbox SET attempts = attempts + 1, next_attempt_at = :next, last_error = :err WHERE id = :id")
        .param("next", Jdbc.ts(nextAttempt)).param("err", shorten(error)).param("id", id).update();
  }

  /** Publication attempts are used up: the command waits for an operator, and later commands of its request wait behind it. */
  public void markBlocked(String id, String error) {
    jdbc.sql("UPDATE kafka_outbox SET status = 'BLOCKED', attempts = attempts + 1, last_error = :err WHERE id = :id").param("err", shorten(error)).param("id", id).update();
  }

  /** Commands of a request that never left and are no longer wanted (the request was cancelled before publication). */
  public int cancelPending(String requestId) {
    return jdbc.sql("UPDATE kafka_outbox SET status = 'CANCELLED' WHERE request_id = :r AND status IN ('PENDING', 'BLOCKED')").param("r", requestId).update();
  }

  /** Seconds since the oldest command still to publish was written; 0 when none. */
  public long oldestPendingAgeSeconds(Instant now) {
    return jdbc.sql("SELECT coalesce(extract(epoch FROM (:now - min(created_at))), 0)::bigint FROM kafka_outbox WHERE status = 'PENDING'")
        .param("now", Jdbc.ts(now)).query(Long.class).single();
  }

  public long countByStatus(String status) {
    return jdbc.sql("SELECT count(*) FROM kafka_outbox WHERE status = :s").param("s", status).query(Long.class).single();
  }

  public List<OutboxMessage> findByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM kafka_outbox WHERE request_id = :r ORDER BY aggregate_sequence").param("r", requestId).query(mapper).list();
  }

  static String shorten(String s) {
    return shorten(s, 2000);
  }

  static String shorten(String s, int max) {
    return s == null ? null : s.length() > max ? s.substring(0, max) : s;
  }
}
