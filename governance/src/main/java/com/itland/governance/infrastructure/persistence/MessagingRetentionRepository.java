package com.itland.governance.infrastructure.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;

/**
 * Removal of delivery bookkeeping that is no longer needed: inbox rows already handled, commands already published or
 * cancelled, work already done. Only for requests that ended before {@code endedBefore} and have no work left, so
 * nothing a retry, a recovery or a duplicate check of a live request relies on is removed. Rows still open
 * (RECEIVED, QUARANTINED, PENDING, BLOCKED, READY, RETRY, RUNNING) are never touched, whatever their age.
 */
@Repository
public class MessagingRetentionRepository {

  private static final String ENDED = """
      SELECT r.id FROM governance_request r
      WHERE r.status IN (:terminal) AND r.updated_at <= :endedBefore
        AND NOT EXISTS (SELECT 1 FROM governance_work_item w WHERE w.request_id = r.id AND w.status <> 'DONE')
      """;

  private final JdbcClient jdbc;

  public MessagingRetentionRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public int purgeInbox(Collection<String> terminalStatuses, Instant endedBefore, int limit) {
    return run("DELETE FROM kafka_inbox WHERE event_id IN (SELECT i.event_id FROM kafka_inbox i WHERE i.status IN ('PROCESSED', 'IGNORED') "
        + "AND i.request_id IN (" + ENDED + ") LIMIT :limit)", terminalStatuses, endedBefore, limit);
  }

  public int purgeOutbox(Collection<String> terminalStatuses, Instant endedBefore, int limit) {
    return run("DELETE FROM kafka_outbox WHERE id IN (SELECT o.id FROM kafka_outbox o WHERE o.status IN ('PUBLISHED', 'CANCELLED') "
        + "AND o.request_id IN (" + ENDED + ") LIMIT :limit)", terminalStatuses, endedBefore, limit);
  }

  public int purgeWork(Collection<String> terminalStatuses, Instant endedBefore, int limit) {
    return run("DELETE FROM governance_work_item WHERE id IN (SELECT w2.id FROM governance_work_item w2 WHERE w2.status = 'DONE' "
        + "AND w2.request_id IN (" + ENDED + ") LIMIT :limit)", terminalStatuses, endedBefore, limit);
  }

  private int run(String sql, Collection<String> terminalStatuses, Instant endedBefore, int limit) {
    return jdbc.sql(sql).param("terminal", terminalStatuses).param("endedBefore", Jdbc.ts(endedBefore)).param("limit", limit).update();
  }
}
