package com.itland.governance.infrastructure.persistence;

import com.itland.governance.domain.request.RequestPlan;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Plan attempts of a request. Contents are immutable; only the status and its revision move. */
@Repository
public class RequestPlanRepository {

  /** One Orchestrator deployment per Governance installation today; the column exists so a second one cannot collide. */
  public static final String DEFAULT_SCOPE = "default";

  private final JdbcClient jdbc;

  public RequestPlanRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private static final RowMapper<RequestPlan> MAPPER = (rs, i) -> new RequestPlan(
      rs.getString("id"), rs.getString("request_id"), rs.getInt("attempt_number"), rs.getString("orchestrator_instance_scope"),
      rs.getString("external_plan_id"), rs.getString("plan_digest"), rs.getString("manifest_digest"), rs.getString("state_token"),
      rs.getString("plan_artifact_id"), rs.getInt("context_contract_version"), RequestPlan.Status.valueOf(rs.getString("status")),
      Jdbc.instant(rs, "valid_until"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "updated_at"), rs.getLong("revision"));

  /**
   * Records the next attempt of the request. The same external plan delivered again returns the existing row; an
   * earlier attempt still marked PROPOSED becomes SUPERSEDED.
   */
  public RequestPlan recordAttempt(String requestId, String externalPlanId, String planDigest, String manifestDigest, String stateTokenJson,
                                   String planArtifactId, int contextContractVersion, Instant validUntil, Instant now) {
    Optional<RequestPlan> existing = findByExternalId(externalPlanId);
    if (existing.isPresent()) return existing.get();
    jdbc.sql("UPDATE request_plan SET status = 'SUPERSEDED', revision = revision + 1, updated_at = :now WHERE request_id = :r AND status = 'PROPOSED'")
        .param("now", Jdbc.ts(now)).param("r", requestId).update();
    int attempt = jdbc.sql("SELECT COALESCE(MAX(attempt_number), 0) + 1 FROM request_plan WHERE request_id = :r").param("r", requestId).query(Integer.class).single();
    String id = "plan-" + UUID.randomUUID();
    jdbc.sql("""
        INSERT INTO request_plan (id, request_id, attempt_number, orchestrator_instance_scope, external_plan_id, plan_digest, manifest_digest, state_token,
          plan_artifact_id, context_contract_version, status, valid_until, created_at, updated_at)
        VALUES (:id, :request, :attempt, :scope, :external, :digest, :mdigest, cast(:token as jsonb), :artifact, :contract, 'PROPOSED', :validUntil, :now, :now)
        """)
        .param("id", id).param("request", requestId).param("attempt", attempt).param("scope", DEFAULT_SCOPE).param("external", externalPlanId)
        .param("digest", planDigest).param("mdigest", manifestDigest).param("token", stateTokenJson).param("artifact", planArtifactId)
        .param("contract", contextContractVersion).param("validUntil", Jdbc.ts(validUntil)).param("now", Jdbc.ts(now)).update();
    return findById(id).orElseThrow();
  }

  public Optional<RequestPlan> findById(String id) {
    return jdbc.sql("SELECT * FROM request_plan WHERE id = :id").param("id", id).query(MAPPER).optional();
  }

  public Optional<RequestPlan> findByExternalId(String externalPlanId) {
    return jdbc.sql("SELECT * FROM request_plan WHERE orchestrator_instance_scope = :s AND external_plan_id = :e")
        .param("s", DEFAULT_SCOPE).param("e", externalPlanId).query(MAPPER).optional();
  }

  public List<RequestPlan> findByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM request_plan WHERE request_id = :r ORDER BY attempt_number").param("r", requestId).query(MAPPER).list();
  }

  /** Moves the status of the attempt behind an external plan id; a no-op when the plan is unknown or already there. */
  public void mark(String externalPlanId, RequestPlan.Status status, Instant now) {
    if (externalPlanId == null) return;
    jdbc.sql("""
        UPDATE request_plan SET status = :s, revision = revision + 1, updated_at = :now
        WHERE orchestrator_instance_scope = :scope AND external_plan_id = :e AND status <> :s
        """).param("s", status.name()).param("now", Jdbc.ts(now)).param("scope", DEFAULT_SCOPE).param("e", externalPlanId).update();
  }
}
