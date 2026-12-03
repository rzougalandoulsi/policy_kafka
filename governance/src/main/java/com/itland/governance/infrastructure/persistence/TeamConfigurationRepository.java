package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.team.TeamConfiguration;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.domain.team.TeamConfigurationChange;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The team configuration in the shape of input contract 2.0 (one list of prefixes, one quota map), assembled from the
 * normalized tables: profile, active prefixes and the team's EACH_ENVIRONMENT quota overrides. Kept for the
 * {@code PUT /api/v1/admin/teams/{teamId}} endpoint and the 2.0 policy input until both are retired.
 */
@Repository
public class TeamConfigurationRepository {

  private final JdbcClient jdbc;
  private final TeamGovernanceRepository governance;
  private Json json; // not final: referenced from row-mapper field initializers

  public TeamConfigurationRepository(JdbcClient jdbc, Json json, TeamGovernanceRepository governance) {
    this.jdbc = jdbc;
    this.json = json;
    this.governance = governance;
  }

  private final RowMapper<TeamConfigurationChange> changeMapper = (rs, i) -> new TeamConfigurationChange(
      rs.getLong("id"), rs.getString("team_id"), rs.getLong("version"), json.readMap(rs.getString("content")), rs.getString("action"),
      rs.getString("changed_by"), Jdbc.instant(rs, "changed_at"), rs.getString("comment"));

  public Optional<TeamConfiguration> findById(String teamId) {
    return governance.findProfile(teamId).map(this::view);
  }

  /**
   * Row lock serialising quota admission per team; must run inside a transaction. Empty when the team has no stored
   * profile (and therefore no team allocation to protect).
   */
  public Optional<TeamConfiguration> lockById(String teamId) {
    return governance.lockProfile(teamId).map(this::view);
  }

  public List<TeamConfiguration> list() {
    return governance.listProfiles().stream().map(this::view).toList();
  }

  @SuppressWarnings("unchecked")
  private TeamConfiguration view(TeamGovernance.Profile p) {
    Instant now = Instant.now();
    List<String> prefixes = governance.activePrefixes(p.teamId()).stream().map(TeamGovernance.Prefix::prefix).distinct().toList();
    Map<String, Long> quotas = new java.util.TreeMap<>();
    for (TeamGovernance.QuotaOverride o : governance.activeOverrides(p.teamId())) {
      String key = TeamGovernance.METRIC_KEYS.get(o.metric());
      if (key != null && TeamGovernance.SCOPE_EACH_ENVIRONMENT.equals(o.scopeKey()) && o.effectiveAt(now)) quotas.put(key, o.limitValue());
    }
    Object roles = p.policyParameters().get("allowedRoles");
    Object environments = p.policyParameters().get("environments");
    return new TeamConfiguration(p.teamId(), p.revision(), prefixes, quotas,
        roles instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of(),
        environments instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of(),
        p.source(), p.sourceVersion(), p.syncedAt(), p.comment(), String.valueOf(p.updatedBy().get("id")), p.createdAt(), p.updatedAt());
  }

  /**
   * Replaces the whole configuration of the team (legacy semantics): prefixes and EACH_ENVIRONMENT overrides that are
   * not in {@code c} are revoked, missing ones are added, and the profile revision moves by one. Returns the stored view.
   */
  public TeamConfiguration upsert(TeamConfiguration c, Instant now) {
    String actor = c.updatedBy();
    Map<String, Object> parameters = new java.util.LinkedHashMap<>();
    TeamGovernance.Profile existing = governance.lockProfile(c.teamId()).orElse(null);
    if (existing != null) parameters.putAll(existing.policyParameters());
    parameters.put("allowedRoles", c.allowedRoles());
    parameters.put("environments", c.environments());
    if (existing == null) {
      governance.insertProfile(c.teamId(), TeamGovernance.Status.ACTIVE, parameters, null, c.source(), c.sourceVersion(), c.syncedAt(), c.comment(), actor, now);
    } else {
      governance.touchProfile(c.teamId(), null, parameters, c.comment(), actor, now);
      governance.setOwnership(c.teamId(), c.source(), c.sourceVersion(), c.syncedAt());
    }
    List<TeamGovernance.Prefix> current = governance.activePrefixes(c.teamId());
    for (TeamGovernance.Prefix p : current) {
      if (!c.authorizedPrefixes().contains(p.prefix())) governance.revokePrefix(c.teamId(), p.id(), actor, now);
    }
    for (String prefix : c.authorizedPrefixes()) {
      if (current.stream().noneMatch(p -> p.prefix().equals(prefix))) {
        governance.insertPrefix(c.teamId(), TeamGovernance.RESOURCE_ALL, TeamGovernance.SCOPE_GLOBAL, prefix, actor, now);
      }
    }
    for (Map.Entry<String, String> metric : TeamGovernance.METRIC_KEYS.entrySet()) {
      Long wanted = c.quotas().get(metric.getValue());
      TeamGovernance.QuotaOverride active = governance.activeOverrides(c.teamId()).stream()
          .filter(o -> o.metric().equals(metric.getKey()) && TeamGovernance.SCOPE_EACH_ENVIRONMENT.equals(o.scopeKey())).findFirst().orElse(null);
      if (active != null && (wanted == null || wanted != active.limitValue() || !active.effectiveAt(now))) {
        governance.revokeOverride(c.teamId(), metric.getKey(), TeamGovernance.SCOPE_EACH_ENVIRONMENT, actor, now);
        active = null;
      }
      if (wanted != null && active == null) {
        governance.insertOverride(c.teamId(), metric.getKey(), TeamGovernance.SCOPE_EACH_ENVIRONMENT, wanted, null, c.comment(), actor, now);
      }
    }
    return findById(c.teamId()).orElseThrow();
  }

  public boolean delete(String teamId) {
    return governance.removeProfile(teamId);
  }

  public void recordChange(String teamId, long version, Map<String, Object> content, String action, String by, Instant at, String comment) {
    jdbc.sql("INSERT INTO team_configuration_history (team_id, version, content, action, changed_by, changed_at, comment) VALUES (:t, :v, cast(:c as jsonb), :a, :by, :at, :comment)")
        .param("t", teamId).param("v", version).param("c", json.write(content)).param("a", action).param("by", by).param("at", Jdbc.ts(at)).param("comment", comment).update();
  }

  public List<TeamConfigurationChange> history(String teamId, int limit) {
    return jdbc.sql("SELECT * FROM team_configuration_history WHERE team_id = :t ORDER BY id DESC LIMIT :l")
        .param("t", teamId).param("l", limit).query(changeMapper).list();
  }
}
