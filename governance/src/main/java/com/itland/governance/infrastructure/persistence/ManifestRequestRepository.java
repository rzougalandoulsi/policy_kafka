package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.manifest.Manifest;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestMode;
import com.itland.governance.domain.request.RequestStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class ManifestRequestRepository {

  private final JdbcClient jdbc;
  private Json json; // not final: referenced from row-mapper field initializers

  public ManifestRequestRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private final RowMapper<ManifestRequest> mapper = (rs, i) -> new ManifestRequest(
      rs.getString("id"), rs.getString("principal_id"), rs.getString("idempotency_key"),
      rs.getString("team_id"), rs.getString("repository_id"), rs.getString("environment"),
      json.read(rs.getString("manifest"), Manifest.class), rs.getString("manifest_digest"),
      RequestStatus.valueOf(rs.getString("status")), rs.getString("plan_id"), rs.getString("plan_digest"),
      Jdbc.longOrNull(rs, "state_version"), rs.getString("failure_reason"), rs.getLong("version"),
      Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "updated_at"), Jdbc.instant(rs, "completed_at"),
      RequestMode.valueOf(rs.getString("mode")), rs.getString("source_commit"), rs.getString("status_reason_code"), rs.getString("current_plan_id"));

  public void insert(ManifestRequest r) {
    jdbc.sql("""
        INSERT INTO governance_request (id, principal_id, idempotency_key, team_id, repository_id, environment, manifest,
          manifest_digest, status, version, created_at, updated_at, mode, source_commit, request_digest, idempotency_scope)
        VALUES (:id, :principal, :key, :team, :repo, :env, cast(:manifest as jsonb), :digest, :status, 0, :created, :created,
          :mode, :sourceCommit, :requestDigest, :scope)
        """)
        .param("mode", r.mode().name()).param("sourceCommit", r.sourceCommit())
        .param("requestDigest", requestDigest(r)).param("scope", r.principalId() + "|MANIFEST_SUBMISSION|" + r.teamId())
        .param("id", r.id()).param("principal", r.principalId()).param("key", r.idempotencyKey())
        .param("team", r.teamId()).param("repo", r.repositoryId()).param("env", r.environment())
        .param("manifest", json.write(r.manifest())).param("digest", r.manifestDigest())
        .param("status", r.status().name()).param("created", Jdbc.ts(r.createdAt()))
        .update();
    history(r.id(), null, r.status(), "created", null, r.createdAt());
  }

  /**
   * A team registration request: no repository, no environment and an empty manifest; what is being registered is kept
   * in {@code registration}. The idempotency rules of submissions apply (same key, other content: conflict).
   */
  public void insertRegistration(ManifestRequest r, String registrationJson, String requestDigest) {
    jdbc.sql("""
        INSERT INTO governance_request (id, principal_id, idempotency_key, team_id, repository_id, environment, manifest,
          manifest_digest, status, version, created_at, updated_at, mode, request_kind, request_digest, idempotency_scope, registration)
        VALUES (:id, :principal, :key, :team, :repo, :env, cast(:manifest as jsonb), :digest, :status, 0, :created, :created,
          'APPLY', 'TEAM_REGISTRATION', :requestDigest, :scope, cast(:registration as jsonb))
        """)
        .param("requestDigest", requestDigest).param("scope", r.principalId() + "|TEAM_REGISTRATION|" + r.teamId())
        .param("id", r.id()).param("principal", r.principalId()).param("key", r.idempotencyKey())
        .param("team", r.teamId()).param("repo", r.repositoryId()).param("env", r.environment())
        .param("manifest", json.write(r.manifest())).param("digest", r.manifestDigest())
        .param("status", r.status().name()).param("created", Jdbc.ts(r.createdAt())).param("registration", registrationJson)
        .update();
    history(r.id(), null, r.status(), "created", null, r.createdAt());
  }

  /** What a team registration request registers; empty for a manifest submission. */
  public Optional<Map<String, Object>> registrationOf(String id) {
    return jdbc.sql("SELECT registration FROM governance_request WHERE id = :id AND request_kind = 'TEAM_REGISTRATION'").param("id", id)
        .query(String.class).optional().map(json::readMap);
  }

  public Optional<String> storedRequestDigest(String id) {
    return jdbc.sql("SELECT request_digest FROM governance_request WHERE id = :id").param("id", id).query(String.class).optional();
  }

  /** Identity of the operation for idempotency: the same key with another digest is a conflict. Mode is part of it. */
  public static String requestDigest(ManifestRequest r) {
    return com.itland.platform.contracts.Digests.sha256(String.join("\n", "MANIFEST_SUBMISSION", r.mode().name(), r.teamId(), r.repositoryId(),
        r.environment(), r.manifestDigest()));
  }

  public void linkSubmission(String requestId, String artifactId) {
    jdbc.sql("UPDATE governance_request SET submitted_artifact_id = :a WHERE id = :id").param("a", artifactId).param("id", requestId).update();
  }

  /** Moves the convenience pointer to a new plan attempt; historical attempts stay. */
  public void pointToPlan(String requestId, String requestPlanId) {
    jdbc.sql("UPDATE governance_request SET current_plan_id = :p WHERE id = :id").param("p", requestPlanId).param("id", requestId).update();
  }

  public void reasonCode(String requestId, String reasonCode) {
    jdbc.sql("UPDATE governance_request SET status_reason_code = :c WHERE id = :id").param("c", reasonCode).param("id", requestId).update();
  }

  public Optional<ManifestRequest> findById(String id) {
    return jdbc.sql("SELECT * FROM governance_request WHERE id = :id").param("id", id).query(mapper).optional();
  }

  public Optional<ManifestRequest> findByIdempotency(String principalId, String key) {
    return jdbc.sql("SELECT * FROM governance_request WHERE principal_id = :p AND idempotency_key = :k")
        .param("p", principalId).param("k", key).query(mapper).optional();
  }

  /** A request without its manifest, for listings. */
  public record Summary(String id, String kind, RequestStatus status, String planId, String statusReasonCode, String teamId, String repositoryId,
                        String environment, String mode, String principalId, Instant createdAt, Instant updatedAt, Instant completedAt) {}

  /**
   * Requests, newest first. {@code statuses} null: any status. EVALUATION_ERROR rows are matched apart, by whether
   * the request has a plan. The cursor is the creation time and id of the last row of the previous page.
   */
  public List<Summary> list(String teamId, String environment, String repositoryId, java.util.Collection<RequestStatus> statuses,
                            boolean errorsWithoutPlan, boolean errorsWithPlan, Instant beforeCreatedAt, String beforeId, int limit) {
    List<String> names = statuses == null || statuses.isEmpty() ? List.of("-") : statuses.stream().map(Enum::name).toList();
    return jdbc.sql("""
        SELECT id, request_kind, status, plan_id, status_reason_code, team_id, repository_id, environment, mode, principal_id,
               created_at, updated_at, completed_at
        FROM governance_request
        WHERE (cast(:team as text) IS NULL OR team_id = :team)
          AND (cast(:env as text) IS NULL OR environment = :env)
          AND (cast(:repo as text) IS NULL OR repository_id = :repo)
          AND (cast(:any as boolean) OR status IN (:statuses)
               OR (status = 'EVALUATION_ERROR' AND ((cast(:errNoPlan as boolean) AND plan_id IS NULL) OR (cast(:errPlan as boolean) AND plan_id IS NOT NULL))))
          AND (cast(:before as timestamptz) IS NULL OR (created_at, id) < (cast(:before as timestamptz), :beforeId))
        ORDER BY created_at DESC, id DESC LIMIT :limit
        """)
        .param("team", teamId).param("env", environment).param("repo", repositoryId).param("any", statuses == null).param("statuses", names)
        .param("errNoPlan", errorsWithoutPlan).param("errPlan", errorsWithPlan)
        .param("before", beforeCreatedAt == null ? null : Jdbc.ts(beforeCreatedAt)).param("beforeId", beforeId == null ? "" : beforeId).param("limit", limit)
        .query((rs, i) -> new Summary(rs.getString("id"), rs.getString("request_kind"), RequestStatus.valueOf(rs.getString("status")),
            rs.getString("plan_id"), rs.getString("status_reason_code"), rs.getString("team_id"), rs.getString("repository_id"),
            rs.getString("environment"), rs.getString("mode"), rs.getString("principal_id"), Jdbc.instant(rs, "created_at"),
            Jdbc.instant(rs, "updated_at"), Jdbc.instant(rs, "completed_at")))
        .list();
  }

  public List<ManifestRequest> findByStatus(RequestStatus status, int limit) {
    return jdbc.sql("SELECT * FROM governance_request WHERE status = :s ORDER BY updated_at LIMIT :l")
        .param("s", status.name()).param("l", limit).query(mapper).list();
  }

  /**
   * Optimistic transition: succeeds only when the row still has the expected version. Returns the new version.
   * Callers must have checked {@code RequestLifecycle.canTransition} first.
   */
  public boolean transition(String id, long expectedVersion, RequestStatus from, RequestStatus to, String reason,
                            String eventId, String planId, String planDigest, Long stateVersion, Instant now) {
    int updated = jdbc.sql("""
        UPDATE governance_request SET status = :to, version = version + 1, updated_at = :now,
          plan_id = COALESCE(cast(:planId as text), plan_id), plan_digest = COALESCE(cast(:planDigest as text), plan_digest),
          state_version = COALESCE(cast(:stateVersion as bigint), state_version),
          failure_reason = :reason,
          completed_at = CASE WHEN cast(:terminal as boolean) THEN :now ELSE completed_at END
        WHERE id = :id AND version = :version
        """)
        .param("to", to.name()).param("now", Jdbc.ts(now)).param("planId", planId).param("planDigest", planDigest)
        .param("stateVersion", stateVersion).param("reason", reason).param("terminal", to.terminal())
        .param("id", id).param("version", expectedVersion)
        .update();
    if (updated == 1) {
      history(id, from, to, reason, eventId, now);
      return true;
    }
    return false;
  }

  private void history(String requestId, RequestStatus from, RequestStatus to, String reason, String eventId, Instant at) {
    jdbc.sql("INSERT INTO request_status_history (request_id, from_status, to_status, reason, event_id, occurred_at) VALUES (:r, :f, :t, :reason, :e, :at)")
        .param("r", requestId).param("f", from == null ? null : from.name()).param("t", to.name())
        .param("reason", reason).param("e", eventId).param("at", Jdbc.ts(at)).update();
  }

  public record HistoryEntry(String fromStatus, String toStatus, String reason, String eventId, Instant occurredAt) {}

  public List<HistoryEntry> history(String requestId) {
    return jdbc.sql("SELECT * FROM request_status_history WHERE request_id = :r ORDER BY occurred_at, id")
        .param("r", requestId)
        .query((rs, i) -> new HistoryEntry(rs.getString("from_status"), rs.getString("to_status"), rs.getString("reason"),
            rs.getString("event_id"), Jdbc.instant(rs, "occurred_at")))
        .list();
  }
}
