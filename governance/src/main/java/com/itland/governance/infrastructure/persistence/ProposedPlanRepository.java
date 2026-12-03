package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.request.ProposedPlan;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class ProposedPlanRepository {

  private static final TypeReference<List<ProposedPlan.PlannedActionView>> ACTIONS = new TypeReference<>() {};

  private final JdbcClient jdbc;
  private Json json; // not final: referenced from row-mapper field initializers

  public ProposedPlanRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private final RowMapper<ProposedPlan> mapper = (rs, i) -> new ProposedPlan(
      rs.getString("plan_id"), rs.getString("request_id"), rs.getString("plan_digest"), rs.getString("manifest_digest"),
      rs.getLong("state_version"), json.read(rs.getString("actions"), ACTIONS), rs.getString("event_id"), Jdbc.instant(rs, "received_at"),
      rs.getString("facts") == null ? null : json.readMap(rs.getString("facts")), rs.getString("state_token"));

  public void upsert(ProposedPlan p) {
    jdbc.sql("""
        INSERT INTO proposed_plan (plan_id, request_id, plan_digest, manifest_digest, state_version, actions, event_id, received_at, facts, state_token)
        VALUES (:plan, :request, :digest, :mdigest, :sv, cast(:actions as jsonb), :event, :at, cast(:facts as jsonb), :token)
        ON CONFLICT (plan_id) DO NOTHING
        """)
        .param("plan", p.planId()).param("request", p.requestId()).param("digest", p.planDigest()).param("mdigest", p.manifestDigest())
        .param("sv", p.stateVersion()).param("actions", json.write(p.actions())).param("event", p.eventId()).param("at", Jdbc.ts(p.receivedAt()))
        .param("facts", p.facts() == null ? null : json.write(p.facts())).param("token", p.stateToken())
        .update();
  }

  public Optional<ProposedPlan> findByPlanId(String planId) {
    return jdbc.sql("SELECT * FROM proposed_plan WHERE plan_id = :p").param("p", planId).query(mapper).optional();
  }

  public Optional<ProposedPlan> findLatestByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM proposed_plan WHERE request_id = :r ORDER BY received_at DESC LIMIT 1")
        .param("r", requestId).query(mapper).optional();
  }



  /** Usage facts of the most recent plan of the team in one environment; {@code executed} when that plan's request completed. */
  public record ReportedUsage(String environment, java.util.Map<String, Object> usage, boolean executed, java.time.Instant reportedAt) {}

  /**
   * What the Orchestrator last said about the team's usage, per environment: the facts of the latest non dry-run plan.
   * Read for display only; evaluations always use the facts of the plan they evaluate.
   */
  @SuppressWarnings("unchecked")
  public java.util.List<ReportedUsage> latestReportedUsage(String teamId) {
    return jdbc.sql("""
        SELECT DISTINCT ON (r.environment) r.environment, p.facts::text AS facts, r.status, p.received_at
        FROM proposed_plan p JOIN governance_request r ON r.id = p.request_id
        WHERE r.team_id = :t AND r.mode = 'APPLY' AND p.facts IS NOT NULL
        ORDER BY r.environment, p.received_at DESC
        """).param("t", teamId).query((rs, i) -> {
          Object usage = json.readMap(rs.getString("facts")).get("usage");
          return new ReportedUsage(rs.getString("environment"), usage instanceof java.util.Map<?, ?> m ? (java.util.Map<String, Object>) m : java.util.Map.of(),
              "COMPLETED".equals(rs.getString("status")), Jdbc.instant(rs, "received_at"));
        }).list();
  }
}
