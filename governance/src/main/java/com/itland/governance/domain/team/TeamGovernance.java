package com.itland.governance.domain.team;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Team governance configuration in the target model: a profile (status, dynamic policy parameters, revision), literal
 * authorized prefixes, and quota allocations (global definitions, replaced per team by an override). The revision of
 * the profile moves with every change to the profile or to one of the team's prefixes and overrides, so one expected
 * revision guards all of them.
 */
public final class TeamGovernance {

  private TeamGovernance() {}

  public enum Status { PENDING_REGISTRATION, ACTIVE, SUSPENDED, DISABLED }

  /** The limit applies to each environment separately. */
  public static final String SCOPE_EACH_ENVIRONMENT = "EACH_ENVIRONMENT";
  public static final String SCOPE_ENVIRONMENT_PREFIX = "ENV:";
  public static final String RESOURCE_ALL = "ALL";
  public static final String SCOPE_GLOBAL = "GLOBAL";

  /** Quota metrics and the counter key each one has in OPA input contract 2.0 (usage counters use the same keys). */
  public static final Map<String, String> METRIC_KEYS = metricKeys();

  private static Map<String, String> metricKeys() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("TOPICS", "topics");
    m.put("TOPIC_PARTITIONS", "topicPartitions");
    m.put("SCHEMAS", "schemas");
    m.put("IDENTITY_POOLS", "identityPools");
    m.put("SERVICE_ACCOUNTS", "serviceAccounts");
    m.put("CONNECTORS", "connectors");
    m.put("RBAC_BINDINGS", "rbacBindings");
    m.put("FLINK_STATEMENTS", "flinkStatements");
    return java.util.Collections.unmodifiableMap(m);
  }

  public static Optional<String> metricOfKey(String key) {
    return METRIC_KEYS.entrySet().stream().filter(e -> e.getValue().equals(key)).map(Map.Entry::getKey).findFirst();
  }

  public static String environmentScope(String environment) {
    return SCOPE_ENVIRONMENT_PREFIX + environment;
  }

  public static boolean validScope(String scopeKey) {
    return SCOPE_EACH_ENVIRONMENT.equals(scopeKey)
        || (scopeKey != null && scopeKey.startsWith(SCOPE_ENVIRONMENT_PREFIX) && scopeKey.length() > SCOPE_ENVIRONMENT_PREFIX.length());
  }

  public static Map<String, Object> actor(String principalId) {
    return Map.of("type", "system".equals(principalId) ? "SYSTEM" : "USER", "id", principalId);
  }

  public record Profile(String teamId, Status status, Map<String, Object> policyParameters, int parametersSchemaVersion, long revision,
                        String registrationRequestId, String source, String sourceVersion, Instant syncedAt, String comment,
                        Instant createdAt, Instant updatedAt, Map<String, Object> createdBy, Map<String, Object> updatedBy) {
    public boolean active() {
      return status == Status.ACTIVE;
    }
  }

  public record Prefix(String id, String teamId, String resourceType, String scopeKey, String prefix, String status,
                       Instant createdAt, Map<String, Object> createdBy, Instant revokedAt, Map<String, Object> revokedBy) {}

  public record QuotaDefinition(String metric, String scopeKey, String unit, long defaultLimit, boolean enabled, long revision,
                                Instant updatedAt, Map<String, Object> updatedBy, String reason) {}

  public record QuotaOverride(String id, String teamId, String metric, String scopeKey, long limitValue, String status, Instant validFrom,
                              Instant expiresAt, long revision, String reason, Instant createdAt, Map<String, Object> createdBy) {
    /** An expired override is ineffective even while its row still says ACTIVE. */
    public boolean effectiveAt(Instant now) {
      return "ACTIVE".equals(status) && !validFrom.isAfter(now) && (expiresAt == null || expiresAt.isAfter(now));
    }
  }

  /** Where an effective limit comes from, recorded with the evaluation. */
  public record EffectiveLimit(String metric, String scopeKey, long limit, String source, String sourceId, long sourceRevision, Instant validUntil) {}

  /** Everything stored for a team, read in one transaction. */
  public record Snapshot(Profile profile, List<Prefix> prefixes, List<QuotaOverride> overrides) {}
}
