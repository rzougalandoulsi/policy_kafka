package com.itland.governance.infrastructure.persistence;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;

@Repository
public class InboxRepository {

  public record InboxEntry(String eventId, String topic, int partition, long offset, String eventType, String requestId, String recordType,
                           String payloadJson, String status, int attempts) {}

  private final JdbcClient jdbc;

  public InboxRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private final RowMapper<InboxEntry> mapper = (rs, i) -> new InboxEntry(rs.getString("event_id"), rs.getString("topic"), rs.getInt("partition_no"),
      rs.getLong("offset_no"), rs.getString("event_type"), rs.getString("request_id"), rs.getString("record_type"), rs.getString("payload"),
      rs.getString("status"), rs.getInt("attempts"));

  /** Returns false when the event id was seen before (idempotent consumer). */
  public boolean insertIfAbsent(String eventId, String producerId, String topic, int partition, long offset, String eventType, String requestId, String recordType,
                                String payloadJson, String payloadDigest, Instant now) {
    return jdbc.sql("""
        INSERT INTO kafka_inbox (event_id, producer_id, topic, partition_no, offset_no, event_type, request_id, record_type, payload, payload_digest, status, attempts, received_at)
        VALUES (:e, :producer, :t, :p, :o, :type, :r, :rt, cast(:payload as jsonb), :digest, 'RECEIVED', 0, :now)
        ON CONFLICT DO NOTHING
        """)
        .param("e", eventId).param("producer", producerId).param("t", topic).param("p", partition).param("o", offset).param("type", eventType).param("r", requestId)
        .param("rt", recordType).param("payload", payloadJson).param("digest", payloadDigest).param("now", Jdbc.ts(now)).update() == 1;
  }

  /** Digest of the content stored under an event id; empty for events received before digests were recorded. */
  public java.util.Optional<String> payloadDigest(String eventId) {
    return jdbc.sql("SELECT payload_digest FROM kafka_inbox WHERE event_id = :e AND payload_digest IS NOT NULL").param("e", eventId).query(String.class).optional();
  }

  public java.util.Optional<InboxEntry> find(String eventId) {
    return jdbc.sql("SELECT * FROM kafka_inbox WHERE event_id = :e").param("e", eventId).query(mapper).optional();
  }

  public void markProcessed(String eventId, String outcome, Instant now) {
    jdbc.sql("UPDATE kafka_inbox SET status = 'PROCESSED', outcome = :o, processed_at = :now, next_attempt_at = NULL, last_error = NULL WHERE event_id = :e")
        .param("o", outcome).param("now", Jdbc.ts(now)).param("e", eventId).update();
  }

  public void markIgnored(String eventId, String outcome, Instant now) {
    jdbc.sql("UPDATE kafka_inbox SET status = 'IGNORED', outcome = :o, processed_at = :now, next_attempt_at = NULL WHERE event_id = :e")
        .param("o", outcome).param("now", Jdbc.ts(now)).param("e", eventId).update();
  }

  /** Processing was given up: the event stays as evidence and an operator decides. */
  public void markQuarantined(String eventId, String error, Instant now) {
    jdbc.sql("UPDATE kafka_inbox SET status = 'QUARANTINED', attempts = attempts + 1, last_error = :err, processed_at = :now, next_attempt_at = NULL WHERE event_id = :e")
        .param("err", OutboxRepository.shorten(error)).param("now", Jdbc.ts(now)).param("e", eventId).update();
  }

  public long countByStatus(String status) {
    return jdbc.sql("SELECT count(*) FROM kafka_inbox WHERE status = :s").param("s", status).query(Long.class).single();
  }
}
