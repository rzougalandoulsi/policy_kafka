package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.exception.PolicyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public class PolicyExceptionRepository {

  private final JdbcClient jdbc;
  private Json json; // not final: referenced from row-mapper field initializers

  public PolicyExceptionRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private final RowMapper<PolicyException> mapper = (rs, i) -> new PolicyException(
      rs.getString("id"), rs.getString("policy_id"), rs.getString("principal_id"), rs.getString("team_id"), rs.getString("environment"),
      rs.getString("resource_pattern"), json.readStrings(rs.getString("action_types")), rs.getString("reason"), Jdbc.instant(rs, "expires_at"),
      rs.getString("created_by"), Jdbc.instant(rs, "created_at"), rs.getString("revoked_by"), Jdbc.instant(rs, "revoked_at"), rs.getString("revoke_reason"),
      rs.getString("policy_semantics_version"), rs.getString("constraint_key"), rs.getString("subject_type"), json.readMap(rs.getString("subject_ref")),
      json.readMap(rs.getString("scope")), Jdbc.instant(rs, "valid_from"), rs.getString("status"), rs.getLong("revision"), rs.getString("review_note"));

  public void insert(PolicyException e) {
    jdbc.sql("""
        INSERT INTO policy_exception (id, policy_id, principal_id, team_id, environment, resource_pattern, action_types, reason, expires_at, created_by,
          created_at, policy_semantics_version, constraint_key, subject_type, subject_ref, scope, valid_from, status, revision, approved_by)
        VALUES (:id, :policy, :principal, :team, :env, :pattern, cast(:actions as jsonb), :reason, :expires, :by, :now, :semantics, :constraint,
          :subjectType, cast(:subject as jsonb), cast(:scope as jsonb), :validFrom, :status, :revision, :by)
        """)
        .param("id", e.id()).param("policy", e.policyId()).param("principal", e.principalId()).param("team", e.teamId()).param("env", e.environment())
        .param("pattern", e.resourcePattern()).param("actions", json.write(e.actionTypes())).param("reason", e.reason())
        .param("expires", Jdbc.ts(e.expiresAt())).param("by", e.createdBy()).param("now", Jdbc.ts(e.createdAt()))
        .param("semantics", e.policySemanticsVersion()).param("constraint", e.constraintKey()).param("subjectType", e.subjectType())
        .param("subject", json.write(e.subject())).param("scope", json.write(e.scope())).param("validFrom", Jdbc.ts(e.validFrom()))
        .param("status", e.status()).param("revision", e.revision())
        .update();
  }

  public Optional<PolicyException> findById(String id) {
    return jdbc.sql("SELECT * FROM policy_exception WHERE id = :id").param("id", id).query(mapper).optional();
  }

  /**
   * Grants of a team that could lift a finding of one of the given policies for this caller: active, inside their
   * validity window, granted to the team or to the caller. Whether one applies (scope, stage, operation, constraint) is
   * decided by OPA; this only keeps the final input small.
   */
  public List<PolicyException> findCandidates(String teamId, String principalId, Collection<String> policyIds, Instant now) {
    if (policyIds.isEmpty()) return List.of();
    return jdbc.sql("""
        SELECT * FROM policy_exception
        WHERE team_id = :team AND policy_id IN (:policies) AND status = 'ACTIVE' AND valid_from <= :now AND expires_at > :now
          AND (subject_type = 'TEAM' OR subject_ref ->> 'subject' = :principal)
        ORDER BY id
        """)
        .param("team", teamId).param("policies", policyIds).param("principal", principalId).param("now", Jdbc.ts(now))
        .query(mapper).list();
  }

  public List<PolicyException> list(String teamId, String policyId, String status, boolean includeInactive, Instant now) {
    return jdbc.sql("""
        SELECT * FROM policy_exception
        WHERE (cast(:team as text) IS NULL OR team_id = :team)
          AND (cast(:policy as text) IS NULL OR policy_id = :policy)
          AND (cast(:status as text) IS NULL OR status = :status)
          AND (cast(:all as boolean) OR (status = 'ACTIVE' AND expires_at > :now))
        ORDER BY created_at DESC
        """)
        .param("team", teamId).param("policy", policyId).param("status", status).param("all", includeInactive).param("now", Jdbc.ts(now))
        .query(mapper).list();
  }

  /** Revokes an exception that is not revoked yet and moves its revision. */
  public boolean revoke(String id, String by, String reason, Instant now) {
    return jdbc.sql("""
        UPDATE policy_exception SET status = 'REVOKED', revoked_by = :by, revoked_at = :now, revoke_reason = :reason, revision = revision + 1
        WHERE id = :id AND revoked_at IS NULL
        """)
        .param("by", by).param("now", Jdbc.ts(now)).param("reason", reason).param("id", id).update() == 1;
  }

  /** True while the exception is still the grant an evaluation used: same revision, active, not expired. Holds a share lock until commit. */
  public boolean stillValid(String id, long revision, Instant now) {
    return jdbc.sql("SELECT 1 FROM policy_exception WHERE id = :id AND revision = :rev AND status = 'ACTIVE' AND valid_from <= :now AND expires_at > :now FOR SHARE")
        .param("id", id).param("rev", revision).param("now", Jdbc.ts(now)).query(Integer.class).optional().isPresent();
  }
}
