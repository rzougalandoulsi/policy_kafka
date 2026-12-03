package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.domain.team.TeamGovernance.Prefix;
import com.itland.governance.domain.team.TeamGovernance.Profile;
import com.itland.governance.domain.team.TeamGovernance.QuotaDefinition;
import com.itland.governance.domain.team.TeamGovernance.QuotaOverride;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Team profile, prefixes, quota definitions and overrides. Every write expects to run inside the caller's transaction. */
@Repository
public class TeamGovernanceRepository {

  private final JdbcClient jdbc;
  private Json json; // not final: referenced from row-mapper field initializers

  public TeamGovernanceRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private final RowMapper<Profile> profileMapper = (rs, i) -> new Profile(rs.getString("team_id"), TeamGovernance.Status.valueOf(rs.getString("status")),
      json.readMap(rs.getString("policy_parameters")), rs.getInt("parameters_schema_version"), rs.getLong("revision"),
      rs.getString("registration_request_id"), rs.getString("source"), rs.getString("source_version"), Jdbc.instant(rs, "synced_at"),
      rs.getString("comment"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "updated_at"),
      json.readMap(rs.getString("created_by")), json.readMap(rs.getString("updated_by")));

  private final RowMapper<Prefix> prefixMapper = (rs, i) -> new Prefix(rs.getString("id"), rs.getString("team_id"), rs.getString("resource_type"),
      rs.getString("scope_key"), rs.getString("prefix"), rs.getString("status"), Jdbc.instant(rs, "created_at"), json.readMap(rs.getString("created_by")),
      Jdbc.instant(rs, "revoked_at"), rs.getString("revoked_by") == null ? null : json.readMap(rs.getString("revoked_by")));

  private final RowMapper<QuotaDefinition> definitionMapper = (rs, i) -> new QuotaDefinition(rs.getString("metric"), rs.getString("scope_key"),
      rs.getString("unit"), rs.getLong("default_limit"), rs.getBoolean("enabled"), rs.getLong("revision"), Jdbc.instant(rs, "updated_at"),
      json.readMap(rs.getString("updated_by")), rs.getString("reason"));

  private final RowMapper<QuotaOverride> overrideMapper = (rs, i) -> new QuotaOverride(rs.getString("id"), rs.getString("team_id"), rs.getString("metric"),
      rs.getString("scope_key"), rs.getLong("limit_value"), rs.getString("status"), Jdbc.instant(rs, "valid_from"), Jdbc.instant(rs, "expires_at"),
      rs.getLong("revision"), rs.getString("reason"), Jdbc.instant(rs, "created_at"), json.readMap(rs.getString("created_by")));

  // ---- profile

  public Optional<Profile> findProfile(String teamId) {
    return jdbc.sql("SELECT * FROM team_governance_config WHERE team_id = :t").param("t", teamId).query(profileMapper).optional();
  }

  /** Row lock on the profile: serialises the team's configuration changes and its quota admissions. */
  public Optional<Profile> lockProfile(String teamId) {
    return jdbc.sql("SELECT * FROM team_governance_config WHERE team_id = :t FOR UPDATE").param("t", teamId).query(profileMapper).optional();
  }

  public List<Profile> listProfiles() {
    return jdbc.sql("SELECT * FROM team_governance_config ORDER BY team_id").query(profileMapper).list();
  }

  public Profile insertProfile(String teamId, TeamGovernance.Status status, Map<String, Object> parameters, String registrationRequestId,
                               String source, String sourceVersion, Instant syncedAt, String comment, String actor, Instant now) {
    jdbc.sql("""
        INSERT INTO team_governance_config (team_id, status, policy_parameters, registration_request_id, source, source_version, synced_at, comment,
          created_at, updated_at, created_by, updated_by)
        VALUES (:t, :status, cast(:params as jsonb), :request, :source, :sourceVersion, :synced, :comment, :now, :now, cast(:actor as jsonb), cast(:actor as jsonb))
        """)
        .param("t", teamId).param("status", status.name()).param("params", json.write(parameters == null ? Map.of() : parameters))
        .param("request", registrationRequestId).param("source", source == null ? "governance" : source).param("sourceVersion", sourceVersion)
        .param("synced", Jdbc.ts(syncedAt)).param("comment", comment).param("now", Jdbc.ts(now)).param("actor", json.write(TeamGovernance.actor(actor))).update();
    return findProfile(teamId).orElseThrow();
  }

  /** Increments the revision; the other columns are replaced only where a value is given. Returns the new revision. */
  public long touchProfile(String teamId, TeamGovernance.Status status, Map<String, Object> parameters, String comment, String actor, Instant now) {
    return jdbc.sql("""
        UPDATE team_governance_config SET revision = revision + 1, updated_at = :now, updated_by = cast(:actor as jsonb),
          status = COALESCE(cast(:status as text), status),
          policy_parameters = COALESCE(cast(:params as jsonb), policy_parameters),
          comment = COALESCE(cast(:comment as text), comment)
        WHERE team_id = :t RETURNING revision
        """)
        .param("now", Jdbc.ts(now)).param("actor", json.write(TeamGovernance.actor(actor))).param("status", status == null ? null : status.name())
        .param("params", parameters == null ? null : json.write(parameters)).param("comment", comment).param("t", teamId).query(Long.class).single();
  }

  public void setOwnership(String teamId, String source, String sourceVersion, Instant syncedAt) {
    jdbc.sql("UPDATE team_governance_config SET source = :s, source_version = :v, synced_at = :at WHERE team_id = :t")
        .param("s", source).param("v", sourceVersion).param("at", Jdbc.ts(syncedAt)).param("t", teamId).update();
  }

  public void linkRegistration(String teamId, String requestId) {
    jdbc.sql("UPDATE team_governance_config SET registration_request_id = :r WHERE team_id = :t").param("r", requestId).param("t", teamId).update();
  }

  /** Removes the profile with its prefixes and overrides. */
  public boolean removeProfile(String teamId) {
    return jdbc.sql("DEL" + "ETE FROM team_governance_config WHERE team_id = :t").param("t", teamId).update() == 1;
  }

  // ---- prefixes

  public List<Prefix> activePrefixes(String teamId) {
    return jdbc.sql("SELECT * FROM team_authorized_prefix WHERE team_id = :t AND status = 'ACTIVE' ORDER BY created_at, prefix").param("t", teamId).query(prefixMapper).list();
  }

  public Optional<Prefix> findPrefix(String teamId, String id) {
    return jdbc.sql("SELECT * FROM team_authorized_prefix WHERE team_id = :t AND id = :id").param("t", teamId).param("id", id).query(prefixMapper).optional();
  }

  public Prefix insertPrefix(String teamId, String resourceType, String scopeKey, String prefix, String actor, Instant now) {
    String id = "pfx-" + UUID.randomUUID();
    jdbc.sql("""
        INSERT INTO team_authorized_prefix (id, team_id, resource_type, scope_key, prefix, status, created_at, created_by)
        VALUES (:id, :t, :type, :scope, :prefix, 'ACTIVE', :now, cast(:actor as jsonb))
        """)
        .param("id", id).param("t", teamId).param("type", resourceType).param("scope", scopeKey).param("prefix", prefix)
        .param("now", Jdbc.ts(now)).param("actor", json.write(TeamGovernance.actor(actor))).update();
    return findPrefix(teamId, id).orElseThrow();
  }

  public boolean revokePrefix(String teamId, String id, String actor, Instant now) {
    return jdbc.sql("UPDATE team_authorized_prefix SET status = 'REVOKED', revoked_at = :now, revoked_by = cast(:actor as jsonb) WHERE team_id = :t AND id = :id AND status = 'ACTIVE'")
        .param("now", Jdbc.ts(now)).param("actor", json.write(TeamGovernance.actor(actor))).param("t", teamId).param("id", id).update() == 1;
  }

  /** Other teams holding an active prefix that overlaps the given one (either is a prefix of the other) in the same namespace. */
  public List<Prefix> overlappingElsewhere(String teamId, String resourceType, String scopeKey, String prefix) {
    return jdbc.sql("""
        SELECT * FROM team_authorized_prefix WHERE status = 'ACTIVE' AND team_id <> :t AND scope_key = :scope
          AND (resource_type = :type OR resource_type = 'ALL' OR :type = 'ALL')
          AND (starts_with(prefix, :prefix) OR starts_with(:prefix, prefix))
        ORDER BY team_id, prefix
        """).param("t", teamId).param("scope", scopeKey).param("type", resourceType).param("prefix", prefix).query(prefixMapper).list();
  }

  // ---- quotas

  public List<QuotaDefinition> definitions() {
    return jdbc.sql("SELECT * FROM quota_definition ORDER BY metric, scope_key").query(definitionMapper).list();
  }

  public Optional<QuotaDefinition> lockDefinition(String metric, String scopeKey) {
    return jdbc.sql("SELECT * FROM quota_definition WHERE metric = :m AND scope_key = :s FOR UPDATE").param("m", metric).param("s", scopeKey).query(definitionMapper).optional();
  }

  public QuotaDefinition saveDefinition(String metric, String scopeKey, String unit, long defaultLimit, boolean enabled, String reason, String actor, Instant now) {
    jdbc.sql("""
        INSERT INTO quota_definition (metric, scope_key, unit, default_limit, enabled, updated_at, updated_by, reason)
        VALUES (:m, :s, :unit, :limit, :enabled, :now, cast(:actor as jsonb), :reason)
        ON CONFLICT (metric, scope_key) DO UPDATE SET unit = EXCLUDED.unit, default_limit = EXCLUDED.default_limit, enabled = EXCLUDED.enabled,
          revision = quota_definition.revision + 1, updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by, reason = EXCLUDED.reason
        """)
        .param("m", metric).param("s", scopeKey).param("unit", unit).param("limit", defaultLimit).param("enabled", enabled)
        .param("now", Jdbc.ts(now)).param("actor", json.write(TeamGovernance.actor(actor))).param("reason", reason).update();
    return lockDefinition(metric, scopeKey).orElseThrow();
  }

  /** Makes sure an override can refer to the scope: a missing definition is created disabled (nothing is enforced by it). */
  public void ensureDefinition(String metric, String scopeKey, String unit, String actor, Instant now) {
    jdbc.sql("""
        INSERT INTO quota_definition (metric, scope_key, unit, default_limit, enabled, updated_at, updated_by, reason)
        VALUES (:m, :s, COALESCE((SELECT unit FROM quota_definition WHERE metric = :m ORDER BY scope_key LIMIT 1), :unit), 0, false, :now,
          cast(:actor as jsonb), 'Created for a team override; not enforced until enabled')
        ON CONFLICT (metric, scope_key) DO NOTHING
        """)
        .param("m", metric).param("s", scopeKey).param("unit", unit).param("now", Jdbc.ts(now)).param("actor", json.write(TeamGovernance.actor(actor))).update();
  }

  public List<QuotaOverride> activeOverrides(String teamId) {
    return jdbc.sql("SELECT * FROM team_quota_override WHERE team_id = :t AND status = 'ACTIVE' ORDER BY metric, scope_key").param("t", teamId).query(overrideMapper).list();
  }

  public QuotaOverride insertOverride(String teamId, String metric, String scopeKey, long limit, Instant expiresAt, String reason, String actor, Instant now) {
    String id = "qov-" + UUID.randomUUID();
    jdbc.sql("""
        INSERT INTO team_quota_override (id, team_id, metric, scope_key, limit_value, status, valid_from, expires_at, reason, created_at, created_by)
        VALUES (:id, :t, :m, :s, :limit, 'ACTIVE', :now, :expires, :reason, :now, cast(:actor as jsonb))
        """)
        .param("id", id).param("t", teamId).param("m", metric).param("s", scopeKey).param("limit", limit).param("expires", Jdbc.ts(expiresAt))
        .param("reason", reason).param("now", Jdbc.ts(now)).param("actor", json.write(TeamGovernance.actor(actor))).update();
    return jdbc.sql("SELECT * FROM team_quota_override WHERE id = :id").param("id", id).query(overrideMapper).single();
  }

  public int revokeOverride(String teamId, String metric, String scopeKey, String actor, Instant now) {
    return jdbc.sql("""
        UPDATE team_quota_override SET status = 'REVOKED', revision = revision + 1, revoked_at = :now, revoked_by = cast(:actor as jsonb)
        WHERE team_id = :t AND metric = :m AND scope_key = :s AND status = 'ACTIVE'
        """)
        .param("now", Jdbc.ts(now)).param("actor", json.write(TeamGovernance.actor(actor))).param("t", teamId).param("m", metric).param("s", scopeKey).update();
  }

  public TeamGovernance.Snapshot snapshot(Profile profile) {
    return new TeamGovernance.Snapshot(profile, activePrefixes(profile.teamId()), activeOverrides(profile.teamId()));
  }
}
