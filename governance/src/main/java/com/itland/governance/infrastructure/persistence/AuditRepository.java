package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Repository
public class AuditRepository {

  public record AuditEntry(long id, Instant occurredAt, String actorId, String action, String targetType, String targetId,
                           String requestId, Map<String, Object> details) {}

  private final JdbcClient jdbc;
  private Json json; // not final: referenced from row-mapper field initializers

  public AuditRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /**
   * Appends one audit event. The actor is stored as a structured reference, the team is taken from the request, and the
   * message that caused the change ({@code eventId}) and the business reason are lifted out of the details.
   */
  public void insert(Instant at, String actor, String action, String targetType, String targetId, String requestId, Map<String, Object> details) {
    Map<String, Object> summary = details == null ? Map.of() : details;
    Object reason = summary.get("reason");
    Object cause = summary.get("eventId");
    jdbc.sql("""
        INSERT INTO audit_event (occurred_at, actor_id, actor_ref, action, target_type, target_id, request_id, team_id, correlation_id, causation_id, reason, change_summary)
        VALUES (:at, :actor, cast(:ref as jsonb), :action, :tt, :ti, :r, (SELECT team_id FROM governance_request WHERE id = :r), :r, :cause, :reason, cast(:d as jsonb))
        """)
        .param("at", Jdbc.ts(at)).param("actor", actor).param("ref", json.write(Map.of("type", "system".equals(actor) ? "SYSTEM" : "USER", "id", actor)))
        .param("action", action).param("tt", targetType).param("ti", targetId).param("r", requestId)
        .param("cause", cause == null ? null : String.valueOf(cause)).param("reason", reason == null ? null : OutboxRepository.shorten(String.valueOf(reason), 500))
        .param("d", json.write(summary)).update();
  }

  public List<AuditEntry> query(String targetType, String targetId, String requestId, String actor, Instant since, int limit) {
    return jdbc.sql("""
        SELECT * FROM audit_event
        WHERE (cast(:tt as text) IS NULL OR target_type = :tt) AND (cast(:ti as text) IS NULL OR target_id = :ti)
          AND (cast(:r as text) IS NULL OR request_id = :r) AND (cast(:actor as text) IS NULL OR actor_id = :actor)
          AND (cast(:since as timestamptz) IS NULL OR occurred_at >= :since)
        ORDER BY occurred_at DESC, id DESC LIMIT :limit
        """)
        .param("tt", targetType).param("ti", targetId).param("r", requestId).param("actor", actor)
        .param("since", Jdbc.ts(since)).param("limit", limit)
        .query((rs, i) -> new AuditEntry(rs.getLong("id"), Jdbc.instant(rs, "occurred_at"), rs.getString("actor_id"), rs.getString("action"),
            rs.getString("target_type"), rs.getString("target_id"), rs.getString("request_id"), json.readMap(rs.getString("change_summary"))))
        .list();
  }
}
