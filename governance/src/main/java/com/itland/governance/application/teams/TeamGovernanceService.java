package com.itland.governance.application.teams;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.policy.NotFoundException;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.domain.team.TeamGovernance.EffectiveLimit;
import com.itland.governance.domain.team.TeamGovernance.Prefix;
import com.itland.governance.domain.team.TeamGovernance.Profile;
import com.itland.governance.domain.team.TeamGovernance.QuotaDefinition;
import com.itland.governance.domain.team.TeamGovernance.QuotaOverride;
import com.itland.governance.infrastructure.persistence.TeamGovernanceRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Administration of a team's governance configuration in the target model. Every change runs under the profile's row
 * lock, checks the revision the caller read, moves the revision by one and appends an audit event, all in the caller's
 * transaction: two administrators editing the same team never overwrite each other silently. All methods are blocking.
 */
@Service
public class TeamGovernanceService {

  /** The caller's expected revision is not the stored one (HTTP 412). */
  public static class RevisionMismatchException extends RuntimeException {
    private final long current;
    public RevisionMismatchException(String what, long expected, long current) {
      super(what + " is at revision " + current + ", not " + expected + "; read it again and repeat the change");
      this.current = current;
    }
    public long current() { return current; }
  }

  /** A replacing change was sent without the revision it is based on (HTTP 428). */
  public static class RevisionRequiredException extends RuntimeException {
    public RevisionRequiredException(String what) { super("If-Match with the revision of " + what + " is required"); }
  }

  /** The team has a governance profile that does not accept requests (HTTP 409). */
  public static class TeamNotActiveException extends RuntimeException {
    public TeamNotActiveException(String teamId, TeamGovernance.Status status) {
      super("Team " + teamId + " is " + status + "; its governance profile must be ACTIVE to submit requests");
    }
  }

  public record View(String teamId, TeamGovernance.Status status, long revision, Map<String, Object> policyParameters, int parametersSchemaVersion,
                     String registrationRequestId, List<Prefix> prefixes, List<QuotaOverride> quotaOverrides, List<EffectiveLimit> effectiveLimits,
                     Instant createdAt, Instant updatedAt, Map<String, Object> updatedBy) {}

  /** A prefix change with what an administrator should know about it: other teams holding an overlapping prefix. */
  public record PrefixChange(Prefix prefix, long revision, List<Prefix> overlapsWithOtherTeams) {}

  public record OverrideChange(QuotaOverride override, long revision) {}

  private static final Set<String> PARAMETER_KEYS = Set.of("allowedRoles", "environments");
  private static final Set<String> RESOURCE_TYPES = Set.of("ALL", "TOPIC", "SCHEMA", "IDENTITY_POOL", "SERVICE_ACCOUNT", "CONNECTOR", "FLINK_STATEMENT");

  private final TeamGovernanceRepository repository;
  private final AuditService audit;
  private final Clock clock;

  public TeamGovernanceService(TeamGovernanceRepository repository, AuditService audit, Clock clock) {
    this.repository = repository;
    this.audit = audit;
    this.clock = clock;
  }

  // ---- reads

  public View get(String teamId) {
    Profile profile = repository.findProfile(teamId).orElseThrow(() -> new NotFoundException("Team " + teamId + " has no governance profile"));
    return view(profile);
  }

  /** Status of the team's stored profile; empty for a team that has none. */
  public java.util.Optional<TeamGovernance.Status> statusOf(String teamId) {
    return repository.findProfile(teamId).map(Profile::status);
  }

  private View view(Profile p) {
    Instant now = clock.instant();
    List<QuotaOverride> overrides = repository.activeOverrides(p.teamId());
    return new View(p.teamId(), p.status(), p.revision(), p.policyParameters(), p.parametersSchemaVersion(), p.registrationRequestId(),
        repository.activePrefixes(p.teamId()), overrides, limits(overrides, repository.definitions(), null, now), p.createdAt(), p.updatedAt(), p.updatedBy());
  }

  public List<QuotaDefinition> definitions() {
    return repository.definitions();
  }

  /**
   * The allocation of each metric for a team in one environment: the team's valid override for that environment, else
   * its override for every environment, else the enabled definition for that environment, else the enabled definition
   * for every environment. A metric with none of these has no limit. Works for teams without a profile (definitions only).
   */
  public List<EffectiveLimit> effectiveLimits(String teamId, String environment, Instant now) {
    return limits(repository.activeOverrides(teamId), repository.definitions(), environment, now);
  }

  /** {@code environment == null}: every scope that has a limit; otherwise the single limit that applies there, per metric. */
  static List<EffectiveLimit> limits(List<QuotaOverride> overrides, List<QuotaDefinition> definitions, String environment, Instant now) {
    Map<String, EffectiveLimit> out = new LinkedHashMap<>();
    Set<String> metrics = new TreeSet<>(TeamGovernance.METRIC_KEYS.keySet());
    definitions.forEach(d -> metrics.add(d.metric()));
    for (String metric : metrics) {
      Set<String> scopes = new TreeSet<>();
      if (environment != null) {
        scopes.add(TeamGovernance.environmentScope(environment));
      } else {
        scopes.add(TeamGovernance.SCOPE_EACH_ENVIRONMENT);
        overrides.stream().filter(o -> o.metric().equals(metric)).forEach(o -> scopes.add(o.scopeKey()));
        definitions.stream().filter(d -> d.metric().equals(metric) && d.enabled()).forEach(d -> scopes.add(d.scopeKey()));
      }
      for (String scope : scopes) {
        EffectiveLimit limit = resolve(metric, scope, overrides, definitions, now);
        if (limit != null) out.put(metric + "|" + scope, limit);
      }
    }
    return List.copyOf(out.values());
  }

  private static EffectiveLimit resolve(String metric, String scope, List<QuotaOverride> overrides, List<QuotaDefinition> definitions, Instant now) {
    List<String> order = scope.equals(TeamGovernance.SCOPE_EACH_ENVIRONMENT) ? List.of(scope) : List.of(scope, TeamGovernance.SCOPE_EACH_ENVIRONMENT);
    for (String s : order) {
      for (QuotaOverride o : overrides) {
        if (o.metric().equals(metric) && o.scopeKey().equals(s) && o.effectiveAt(now)) {
          return new EffectiveLimit(metric, scope, o.limitValue(), "TEAM_OVERRIDE", o.id(), o.revision(), o.expiresAt());
        }
      }
    }
    for (String s : order) {
      for (QuotaDefinition d : definitions) {
        if (d.metric().equals(metric) && d.scopeKey().equals(s) && d.enabled()) {
          return new EffectiveLimit(metric, scope, d.defaultLimit(), "DEFINITION", d.metric() + "|" + d.scopeKey(), d.revision(), null);
        }
      }
    }
    return null;
  }

  /** Refuses a request for a team whose stored profile is not ACTIVE. A team without a profile is not refused here. */
  public void requireAcceptsRequests(String teamId) {
    repository.findProfile(teamId).ifPresent(p -> {
      if (!p.active()) throw new TeamNotActiveException(teamId, p.status());
    });
  }

  // ---- profile

  public View patch(String teamId, Long expectedRevision, TeamGovernance.Status status, Map<String, Object> policyParameters, String reason, String actor) {
    if (expectedRevision == null) throw new RevisionRequiredException("team " + teamId);
    Profile profile = locked(teamId, expectedRevision);
    if (status == null && policyParameters == null) throw new IllegalArgumentException("status or policyParameters is required");
    if (status != null && status != profile.status()) {
      if (status == TeamGovernance.Status.PENDING_REGISTRATION || profile.status() == TeamGovernance.Status.PENDING_REGISTRATION) {
        throw new IllegalStateException("Team " + teamId + " is " + profile.status() + "; registration is completed by the registration request, not by an edit");
      }
    }
    Map<String, Object> parameters = policyParameters == null ? null : validateParameters(policyParameters);
    long revision = repository.touchProfile(teamId, status, parameters, reason, actor, clock.instant());
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("revision", revision);
    details.put("reason", reason == null ? "" : reason);
    if (status != null) details.put("status", Map.of("from", profile.status().name(), "to", status.name()));
    if (parameters != null) details.put("policyParameters", Map.of("from", profile.policyParameters(), "to", parameters));
    audit.record(actor, "TEAM_GOVERNANCE_UPDATED", "team_governance_config", teamId, details);
    return get(teamId);
  }

  static Map<String, Object> validateParameters(Map<String, Object> parameters) {
    for (String key : parameters.keySet()) {
      // An unknown key must not look like a setting that is enforced.
      if (!PARAMETER_KEYS.contains(key)) throw new IllegalArgumentException("unknown policy parameter '" + key + "'; supported: " + new TreeSet<>(PARAMETER_KEYS));
    }
    Object roles = parameters.get("allowedRoles");
    if (roles != null && !(roles instanceof List<?> l && l.stream().allMatch(r -> r instanceof String s && !s.isBlank()))) {
      throw new IllegalArgumentException("policyParameters.allowedRoles must be a list of non-blank strings");
    }
    Object environments = parameters.get("environments");
    if (environments != null && !(environments instanceof Map<?, ?>)) throw new IllegalArgumentException("policyParameters.environments must be an object");
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("allowedRoles", roles == null ? List.of() : roles);
    out.put("environments", environments == null ? Map.of() : environments);
    return out;
  }

  // ---- prefixes

  public PrefixChange allocatePrefix(String teamId, Long expectedRevision, String resourceType, String scopeKey, String prefix, String reason, String actor) {
    Profile profile = locked(teamId, expectedRevision);
    String type = resourceType == null || resourceType.isBlank() ? TeamGovernance.RESOURCE_ALL : resourceType;
    String scope = scopeKey == null || scopeKey.isBlank() ? TeamGovernance.SCOPE_GLOBAL : scopeKey;
    // The policies read every active prefix as applying everywhere (OpaInputAssembler sends GLOBAL): a prefix stored
    // under another scope would look restricted and not be.
    validatePrefixScope(scope);
    validatePrefix(type, prefix);
    List<Prefix> active = repository.activePrefixes(teamId);
    if (active.stream().anyMatch(p -> p.resourceType().equals(type) && p.scopeKey().equals(scope) && p.prefix().equals(prefix))) {
      throw new IllegalStateException("Team " + teamId + " already holds prefix '" + prefix + "' for " + type + " in " + scope);
    }
    if (active.size() >= 50) throw new IllegalArgumentException("at most 50 authorised prefixes per team");
    Instant now = clock.instant();
    Prefix stored = repository.insertPrefix(teamId, type, scope, prefix, actor, now);
    long revision = repository.touchProfile(teamId, null, null, null, actor, now);
    List<Prefix> overlaps = repository.overlappingElsewhere(teamId, type, scope, prefix);
    audit.record(actor, "TEAM_PREFIX_ALLOCATED", "team_governance_config", teamId, Map.of("prefixId", stored.id(), "prefix", prefix, "resourceType", type,
        "scopeKey", scope, "revision", revision, "reason", reason == null ? "" : reason,
        "overlapsWithTeams", overlaps.stream().map(Prefix::teamId).distinct().toList(), "previousRevision", profile.revision()));
    return new PrefixChange(stored, revision, overlaps);
  }

  /** Revoking a prefix changes no existing resource and creates no exemption: later evaluations simply stop accepting it. */
  public PrefixChange revokePrefix(String teamId, Long expectedRevision, String prefixId, String reason, String actor) {
    locked(teamId, expectedRevision);
    Prefix prefix = repository.findPrefix(teamId, prefixId).orElseThrow(() -> new NotFoundException("Prefix " + prefixId + " not found for team " + teamId));
    Instant now = clock.instant();
    if (!repository.revokePrefix(teamId, prefixId, actor, now)) return new PrefixChange(prefix, get(teamId).revision(), List.of()); // already revoked
    long revision = repository.touchProfile(teamId, null, null, null, actor, now);
    audit.record(actor, "TEAM_PREFIX_REVOKED", "team_governance_config", teamId, Map.of("prefixId", prefixId, "prefix", prefix.prefix(),
        "resourceType", prefix.resourceType(), "scopeKey", prefix.scopeKey(), "revision", revision, "reason", reason == null ? "" : reason));
    return new PrefixChange(repository.findPrefix(teamId, prefixId).orElseThrow(), revision, List.of());
  }

  static void validatePrefixScope(String scopeKey) {
    if (!TeamGovernance.SCOPE_GLOBAL.equals(scopeKey)) throw new IllegalArgumentException("scopeKey of a prefix must be GLOBAL");
  }

  static void validatePrefix(String resourceType, String prefix) {
    if (!RESOURCE_TYPES.contains(resourceType)) throw new IllegalArgumentException("resourceType must be one of " + new TreeSet<>(RESOURCE_TYPES));
    // Literal string, never a pattern; compared exactly as stored.
    if (prefix == null || prefix.isEmpty() || prefix.length() > 128 || prefix.chars().anyMatch(Character::isWhitespace)) {
      throw new IllegalArgumentException("prefix must be non-empty, without whitespace, at most 128 characters");
    }
    if (prefix.chars().anyMatch(c -> c == '*' || c == '?' || c == '[' || c == ']' || c == '^' || c == '$' || c == '(' || c == ')' || c == '|' || c == '\\')) {
      throw new IllegalArgumentException("prefix is a literal string; pattern characters are not accepted");
    }
  }

  // ---- quotas

  public QuotaDefinition putDefinition(String metric, String scopeKey, Long expectedRevision, String unit, long defaultLimit, boolean enabled, String reason, String actor) {
    String scope = scope(scopeKey);
    requireMetric(metric);
    if (defaultLimit < 0) throw new IllegalArgumentException("defaultLimit must be a non-negative integer");
    QuotaDefinition existing = repository.lockDefinition(metric, scope).orElse(null);
    if (existing != null) {
      if (expectedRevision == null) throw new RevisionRequiredException("quota definition " + metric + " " + scope);
      if (existing.revision() != expectedRevision) throw new RevisionMismatchException("Quota definition " + metric + " " + scope, expectedRevision, existing.revision());
    }
    String effectiveUnit = unit != null && !unit.isBlank() ? unit : existing != null ? existing.unit() : metric;
    QuotaDefinition stored = repository.saveDefinition(metric, scope, effectiveUnit, defaultLimit, enabled, reason, actor, clock.instant());
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("scopeKey", scope);
    details.put("defaultLimit", defaultLimit);
    details.put("enabled", enabled);
    details.put("revision", stored.revision());
    details.put("reason", reason == null ? "" : reason);
    if (existing != null) details.put("previous", Map.of("defaultLimit", existing.defaultLimit(), "enabled", existing.enabled(), "revision", existing.revision()));
    audit.record(actor, "QUOTA_DEFINITION_UPDATED", "quota_definition", metric, details);
    return stored;
  }

  /** Replaces the team's allocation for the metric and scope: the earlier override is revoked, the new value is not added to it. */
  public OverrideChange putOverride(String teamId, Long expectedRevision, String metric, String scopeKey, long limit, Instant expiresAt, String reason, String actor) {
    if (expectedRevision == null) throw new RevisionRequiredException("team " + teamId);
    locked(teamId, expectedRevision);
    String scope = scope(scopeKey);
    requireMetric(metric);
    Instant now = clock.instant();
    if (limit < 0) throw new IllegalArgumentException("limit must be a non-negative integer");
    if (expiresAt != null && !expiresAt.isAfter(now)) throw new IllegalArgumentException("expiresAt must be in the future");
    if (reason == null || reason.isBlank()) throw new IllegalArgumentException("reason is required for a quota override");
    repository.ensureDefinition(metric, scope, metric, actor, now);
    QuotaOverride previous = repository.activeOverrides(teamId).stream().filter(o -> o.metric().equals(metric) && o.scopeKey().equals(scope)).findFirst().orElse(null);
    repository.revokeOverride(teamId, metric, scope, actor, now);
    QuotaOverride stored = repository.insertOverride(teamId, metric, scope, limit, expiresAt, reason, actor, now);
    long revision = repository.touchProfile(teamId, null, null, null, actor, now);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("overrideId", stored.id());
    details.put("metric", metric);
    details.put("scopeKey", scope);
    details.put("limit", limit);
    details.put("expiresAt", expiresAt == null ? "" : expiresAt.toString());
    details.put("revision", revision);
    details.put("reason", reason);
    if (previous != null) details.put("replaces", Map.of("overrideId", previous.id(), "limit", previous.limitValue()));
    audit.record(actor, "TEAM_QUOTA_OVERRIDE_SET", "team_governance_config", teamId, details);
    return new OverrideChange(stored, revision);
  }

  public long revokeOverride(String teamId, Long expectedRevision, String metric, String scopeKey, String reason, String actor) {
    if (expectedRevision == null) throw new RevisionRequiredException("team " + teamId);
    Profile profile = locked(teamId, expectedRevision);
    String scope = scope(scopeKey);
    Instant now = clock.instant();
    if (repository.revokeOverride(teamId, metric, scope, actor, now) == 0) return profile.revision(); // nothing active: repeating the call is harmless
    long revision = repository.touchProfile(teamId, null, null, null, actor, now);
    audit.record(actor, "TEAM_QUOTA_OVERRIDE_REVOKED", "team_governance_config", teamId,
        Map.of("metric", metric, "scopeKey", scope, "revision", revision, "reason", reason == null ? "" : reason));
    return revision;
  }

  // ---- helpers

  private Profile locked(String teamId, Long expectedRevision) {
    Profile profile = repository.lockProfile(teamId).orElseThrow(() -> new NotFoundException("Team " + teamId + " has no governance profile"));
    if (expectedRevision != null && expectedRevision != profile.revision()) {
      throw new RevisionMismatchException("Team " + teamId, expectedRevision, profile.revision());
    }
    return profile;
  }

  private static String scope(String scopeKey) {
    String scope = scopeKey == null || scopeKey.isBlank() ? TeamGovernance.SCOPE_EACH_ENVIRONMENT : scopeKey;
    if (!TeamGovernance.validScope(scope)) throw new IllegalArgumentException("scopeKey must be EACH_ENVIRONMENT or ENV:<environment>");
    return scope;
  }

  private static void requireMetric(String metric) {
    if (!TeamGovernance.METRIC_KEYS.containsKey(metric)) {
      throw new IllegalArgumentException("unknown quota metric '" + metric + "'; supported: " + new ArrayList<>(TeamGovernance.METRIC_KEYS.keySet()));
    }
  }
}
