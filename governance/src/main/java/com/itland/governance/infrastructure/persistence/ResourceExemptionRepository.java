package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.exception.ResourceExemption;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Resource exemptions and their rules. The evaluation path reads them through one bulk lookup keyed on what detection
 * reported; the administration path lists, shows and revokes them. Enrolment is a separate procedure.
 */
@Repository
public class ResourceExemptionRepository {

  private final JdbcClient jdbc;
  private final Json json;

  public ResourceExemptionRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** Identity of a finding that accepts a legacy grant. {@code incarnationId} is null at admission, where no lifetime is known yet. */
  public record LookupKey(String resourceType, String resourceKey, String incarnationId, String policyId, String policySemanticsVersion,
                          String constraintKey, String propertyPath) {}

  /**
   * Active rules of the team that name one of the given findings, in one query. A key without incarnation matches every
   * lifetime of the resource (admission only defers on it; the plan stage always supplies the incarnation).
   */
  public List<ResourceExemption.Candidate> findCandidates(String teamId, List<LookupKey> keys, Instant now) {
    if (keys.isEmpty()) return List.of();
    List<Map<String, Object>> wanted = new ArrayList<>();
    for (LookupKey k : keys) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("resource_type", k.resourceType());
      row.put("resource_key", k.resourceKey());
      row.put("incarnation_id", k.incarnationId());
      row.put("policy_id", k.policyId());
      row.put("policy_semantics_version", k.policySemanticsVersion());
      row.put("constraint_key", k.constraintKey());
      row.put("property_path", k.propertyPath());
      wanted.add(row);
    }
    return jdbc.sql("""
        WITH wanted AS (
          SELECT DISTINCT * FROM jsonb_to_recordset(cast(:keys as jsonb)) AS k(
            resource_type text, resource_key text, incarnation_id text, policy_id text, policy_semantics_version text,
            constraint_key text, property_path text))
        SELECT DISTINCT e.id AS e_id, e.team_id, e.resource_type, e.resource_key, e.incarnation_id, e.original_repository_id, e.status AS e_status,
               e.revision AS e_revision, e.evidence_reference, e.created_at, e.retired_at, e.revoked_at, e.revoke_reason,
               r.id AS r_id, r.policy_id, r.policy_semantics_version, r.constraint_key, r.property_path, r.comparison_strategy,
               r.tolerated_condition, r.status AS r_status, r.valid_from, r.expires_at, r.revision AS r_revision, r.updated_at
        FROM wanted w
        JOIN resource_exemption e
          ON e.team_id = :team AND e.resource_type = w.resource_type AND e.resource_key = w.resource_key
         AND (w.incarnation_id IS NULL OR e.incarnation_id = w.incarnation_id)
        JOIN resource_exemption_rule r
          ON r.resource_exemption_id = e.id AND r.policy_id = w.policy_id AND r.policy_semantics_version = w.policy_semantics_version
         AND r.constraint_key = w.constraint_key AND r.property_path = w.property_path
        WHERE e.status = 'ACTIVE' AND r.status = 'ACTIVE' AND r.valid_from <= :now AND (r.expires_at IS NULL OR :now < r.expires_at)
        ORDER BY r.id
        """)
        .param("keys", json.write(wanted)).param("team", teamId).param("now", Jdbc.ts(now))
        .query((rs, i) -> new ResourceExemption.Candidate(exemption(rs, List.of()), rule(rs))).list();
  }

  /** One resource lifetime touched by a plan action. */
  public record ResourceRef(String resourceType, String resourceKey, String incarnationId) {}

  /**
   * Every active rule of the given resource lifetimes, in one query: what a plan that updates or deletes those
   * resources could change about their exemptions, whether or not a finding names them.
   */
  public List<ResourceExemption.Candidate> findByResources(String teamId, List<ResourceRef> resources, Instant now) {
    if (resources.isEmpty()) return List.of();
    List<Map<String, Object>> wanted = new ArrayList<>();
    for (ResourceRef k : resources) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("resource_type", k.resourceType());
      row.put("resource_key", k.resourceKey());
      row.put("incarnation_id", k.incarnationId());
      wanted.add(row);
    }
    return jdbc.sql("""
        WITH wanted AS (
          SELECT DISTINCT * FROM jsonb_to_recordset(cast(:keys as jsonb)) AS k(resource_type text, resource_key text, incarnation_id text))
        SELECT DISTINCT e.id AS e_id, e.team_id, e.resource_type, e.resource_key, e.incarnation_id, e.original_repository_id, e.status AS e_status,
               e.revision AS e_revision, e.evidence_reference, e.created_at, e.retired_at, e.revoked_at, e.revoke_reason,
               r.id AS r_id, r.policy_id, r.policy_semantics_version, r.constraint_key, r.property_path, r.comparison_strategy,
               r.tolerated_condition, r.status AS r_status, r.valid_from, r.expires_at, r.revision AS r_revision, r.updated_at
        FROM wanted w
        JOIN resource_exemption e
          ON e.team_id = :team AND e.resource_type = w.resource_type AND e.resource_key = w.resource_key AND e.incarnation_id = w.incarnation_id
        JOIN resource_exemption_rule r ON r.resource_exemption_id = e.id
        WHERE e.status = 'ACTIVE' AND r.status = 'ACTIVE' AND r.valid_from <= :now AND (r.expires_at IS NULL OR :now < r.expires_at)
        ORDER BY r.id
        """)
        .param("keys", json.write(wanted)).param("team", teamId).param("now", Jdbc.ts(now))
        .query((rs, i) -> new ResourceExemption.Candidate(exemption(rs, List.of()), rule(rs))).list();
  }

  // ---- lifecycle from confirmed execution results: a bound only tightens, a closed rule never reopens

  /** The rule with its exemption, both locked for the rest of the transaction; empty when the rule does not exist. */
  public Optional<ResourceExemption.Candidate> lockRule(String ruleId) {
    return jdbc.sql("""
        SELECT e.id AS e_id, e.team_id, e.resource_type, e.resource_key, e.incarnation_id, e.original_repository_id, e.status AS e_status,
               e.revision AS e_revision, e.evidence_reference, e.created_at, e.retired_at, e.revoked_at, e.revoke_reason,
               r.id AS r_id, r.policy_id, r.policy_semantics_version, r.constraint_key, r.property_path, r.comparison_strategy,
               r.tolerated_condition, r.status AS r_status, r.valid_from, r.expires_at, r.revision AS r_revision, r.updated_at
        FROM resource_exemption_rule r JOIN resource_exemption e ON e.id = r.resource_exemption_id
        WHERE r.id = :id FOR UPDATE
        """).param("id", ruleId).query((rs, i) -> new ResourceExemption.Candidate(exemption(rs, List.of()), rule(rs))).optional();
  }

  public boolean tighten(String ruleId, long expectedRevision, Object newToleratedValue, String evidenceReference, String stateToken, Instant now) {
    Map<String, Object> condition = new LinkedHashMap<>();
    condition.put("schemaVersion", 1);
    condition.put("value", newToleratedValue);
    return jdbc.sql("""
        UPDATE resource_exemption_rule SET tolerated_condition = cast(:c as jsonb), revision = revision + 1, updated_at = :now,
          last_confirmed_evidence_ref = :evidence, last_confirmed_state_token = cast(:token as jsonb)
        WHERE id = :id AND revision = :rev AND status = 'ACTIVE'
        """).param("c", json.write(condition)).param("now", Jdbc.ts(now)).param("evidence", evidenceReference)
        .param("token", stateToken == null ? null : json.write(Map.of("opaque", stateToken))).param("id", ruleId).param("rev", expectedRevision).update() == 1;
  }

  /** Ends a rule as REMEDIATED (the resource became compliant) or RETIRED (the resource lifetime ended). */
  public boolean closeRule(String ruleId, long expectedRevision, String status, String evidenceReference, String stateToken, Instant now) {
    return jdbc.sql("""
        UPDATE resource_exemption_rule SET status = :status, revision = revision + 1, updated_at = :now,
          last_confirmed_evidence_ref = :evidence, last_confirmed_state_token = cast(:token as jsonb)
        WHERE id = :id AND revision = :rev AND status = 'ACTIVE'
        """).param("status", status).param("now", Jdbc.ts(now)).param("evidence", evidenceReference)
        .param("token", stateToken == null ? null : json.write(Map.of("opaque", stateToken))).param("id", ruleId).param("rev", expectedRevision).update() == 1;
  }

  /** An exemption without any active rule left has nothing to exempt: it is retired. Returns true when it was. */
  public boolean retireWhenNoRuleIsLeft(String exemptionId, Instant now) {
    return jdbc.sql("""
        UPDATE resource_exemption e SET status = 'RETIRED', retired_at = :now, revision = revision + 1
        WHERE e.id = :id AND e.status = 'ACTIVE'
          AND NOT EXISTS (SELECT 1 FROM resource_exemption_rule r WHERE r.resource_exemption_id = e.id AND r.status = 'ACTIVE')
        """).param("now", Jdbc.ts(now)).param("id", exemptionId).update() == 1;
  }

  public List<ResourceExemption> list(String teamId, String status) {
    List<ResourceExemption> parents = jdbc.sql("""
        SELECT e.id AS e_id, e.team_id, e.resource_type, e.resource_key, e.incarnation_id, e.original_repository_id, e.status AS e_status,
               e.revision AS e_revision, e.evidence_reference, e.created_at, e.retired_at, e.revoked_at, e.revoke_reason
        FROM resource_exemption e
        WHERE (cast(:team as text) IS NULL OR e.team_id = :team) AND (cast(:status as text) IS NULL OR e.status = :status)
        ORDER BY e.team_id, e.resource_type, e.resource_key, e.created_at
        """).param("team", teamId).param("status", status).query((rs, i) -> exemption(rs, List.of())).list();
    return parents.stream().map(p -> withRules(p)).toList();
  }

  public Optional<ResourceExemption> findById(String id) {
    return jdbc.sql("""
        SELECT e.id AS e_id, e.team_id, e.resource_type, e.resource_key, e.incarnation_id, e.original_repository_id, e.status AS e_status,
               e.revision AS e_revision, e.evidence_reference, e.created_at, e.retired_at, e.revoked_at, e.revoke_reason
        FROM resource_exemption e WHERE e.id = :id
        """).param("id", id).query((rs, i) -> exemption(rs, List.of())).optional().map(this::withRules);
  }

  private ResourceExemption withRules(ResourceExemption p) {
    List<ResourceExemption.Rule> rules = jdbc.sql("""
        SELECT r.id AS r_id, r.resource_exemption_id AS e_id, r.policy_id, r.policy_semantics_version, r.constraint_key, r.property_path,
               r.comparison_strategy, r.tolerated_condition, r.status AS r_status, r.valid_from, r.expires_at, r.revision AS r_revision, r.updated_at
        FROM resource_exemption_rule r WHERE r.resource_exemption_id = :id ORDER BY r.policy_id, r.constraint_key, r.property_path
        """).param("id", p.id()).query((rs, i) -> rule(rs)).list();
    return new ResourceExemption(p.id(), p.teamId(), p.resourceType(), p.resourceKey(), p.incarnationId(), p.originalRepositoryId(), p.status(),
        p.revision(), p.evidenceReference(), p.createdAt(), p.retiredAt(), p.revokedAt(), p.revokeReason(), rules);
  }

  /** Revision of an exemption under a row lock, for a guarded change. */
  public Optional<Long> lockRevision(String id) {
    return jdbc.sql("SELECT revision FROM resource_exemption WHERE id = :id FOR UPDATE").param("id", id).query(Long.class).optional();
  }

  /** Revokes the exemption and every rule of it that is still active. Returns false when it was not active. */
  public boolean revoke(String id, Map<String, Object> actor, String reason, Instant now) {
    int changed = jdbc.sql("""
        UPDATE resource_exemption SET status = 'REVOKED', revoked_at = :now, revoked_by = cast(:actor as jsonb), revoke_reason = :reason, revision = revision + 1
        WHERE id = :id AND status = 'ACTIVE'
        """).param("now", Jdbc.ts(now)).param("actor", json.write(actor)).param("reason", reason).param("id", id).update();
    if (changed == 0) return false;
    jdbc.sql("UPDATE resource_exemption_rule SET status = 'REVOKED', revision = revision + 1, updated_at = :now WHERE resource_exemption_id = :id AND status = 'ACTIVE'")
        .param("now", Jdbc.ts(now)).param("id", id).update();
    return true;
  }

  /** True while the rule is still the grant an evaluation used: same revision, rule and resource active, not expired. Holds share locks until commit. */
  public boolean stillValid(String ruleId, long revision, Instant now) {
    return jdbc.sql("""
        SELECT 1 FROM resource_exemption_rule r JOIN resource_exemption e ON e.id = r.resource_exemption_id
        WHERE r.id = :id AND r.revision = :rev AND r.status = 'ACTIVE' AND e.status = 'ACTIVE'
          AND r.valid_from <= :now AND (r.expires_at IS NULL OR :now < r.expires_at)
        FOR SHARE
        """).param("id", ruleId).param("rev", revision).param("now", Jdbc.ts(now)).query(Integer.class).optional().isPresent();
  }

  private ResourceExemption exemption(ResultSet rs, List<ResourceExemption.Rule> rules) throws SQLException {
    return new ResourceExemption(rs.getString("e_id"), rs.getString("team_id"), rs.getString("resource_type"), rs.getString("resource_key"),
        rs.getString("incarnation_id"), rs.getString("original_repository_id"), rs.getString("e_status"), rs.getLong("e_revision"),
        rs.getString("evidence_reference"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "retired_at"), Jdbc.instant(rs, "revoked_at"),
        rs.getString("revoke_reason"), rules);
  }

  private ResourceExemption.Rule rule(ResultSet rs) throws SQLException {
    Map<String, Object> condition = json.readMap(rs.getString("tolerated_condition"));
    return new ResourceExemption.Rule(rs.getString("r_id"), rs.getString("e_id"), rs.getString("policy_id"), rs.getString("policy_semantics_version"),
        rs.getString("constraint_key"), rs.getString("property_path"), rs.getString("comparison_strategy"), condition.get("value"),
        rs.getString("r_status"), Jdbc.instant(rs, "valid_from"), Jdbc.instant(rs, "expires_at"), rs.getLong("r_revision"), Jdbc.instant(rs, "updated_at"));
  }
}
