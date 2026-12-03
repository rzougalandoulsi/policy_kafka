package com.itland.governance.application.evaluation;

import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.manifest.Manifest;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.domain.team.TeamConfiguration;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.domain.usage.UsageSnapshot;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Builds the trusted OPA input (contract 3.0, see contracts/opa/v3/input.schema.json). Principal, team configuration,
 * quotas, facts, grants and policy parameters always come from Governance's own sources (JWT, database, the correlated
 * Orchestrator response); nothing privileged is ever copied from the client request body. The evaluation time is set
 * once per attempt so both passes and every time-based rule see the same instant.
 *
 * <p>The base context is what both passes share. The final input is the base context plus the grants Governance
 * selected after detection and the approval evidence it holds.
 */
public final class OpaInputAssembler {

  public static final int CONTRACT_VERSION = 3;
  public static final String STAGE_MANIFEST = "MANIFEST";
  public static final String STAGE_PLAN = "ACTION_PLAN";
  public static final String PHASE_DETECT = "DETECT";
  public static final String PHASE_FINAL = "FINAL";

  private OpaInputAssembler() {}

  /** Everything one evaluation attempt reads, resolved before the first OPA call. */
  public record Context(String evaluationId, GovernanceStage stage, Instant time, String expectedPolicyRelease, ManifestRequest request,
                        String issuer, Set<String> principalRoles, TeamConfiguration team, String teamStatus,
                        List<TeamGovernance.EffectiveLimit> limits, Map<String, Object> policyConfiguration, UsageSnapshot usage,
                        ProposedPlan plan) {}

  public static String stageName(GovernanceStage stage) {
    return stage == GovernanceStage.REQUEST ? STAGE_MANIFEST : STAGE_PLAN;
  }

  /** The base context: no grants, no approval evidence, phase DETECT. */
  public static Map<String, Object> base(Context c) {
    ManifestRequest r = c.request();
    Map<String, Object> input = new LinkedHashMap<>();
    input.put("contractVersion", CONTRACT_VERSION);
    Map<String, Object> evaluation = new LinkedHashMap<>();
    evaluation.put("id", c.evaluationId());
    evaluation.put("stage", stageName(c.stage()));
    evaluation.put("phase", PHASE_DETECT);
    evaluation.put("time", c.time().toString());
    evaluation.put("expectedPolicyRelease", c.expectedPolicyRelease());
    input.put("evaluation", evaluation);
    Map<String, Object> request = new LinkedHashMap<>();
    request.put("id", r.id());
    request.put("mode", r.mode().name());
    request.put("kind", "MANIFEST_SUBMISSION");
    request.put("teamId", r.teamId());
    request.put("repositoryId", r.repositoryId());
    request.put("environmentId", r.environment());
    request.put("manifestDigest", r.manifestDigest());
    input.put("request", request);
    Map<String, Object> principal = new LinkedHashMap<>();
    principal.put("issuer", c.issuer());
    principal.put("subject", r.principalId());
    principal.put("authorizedTeamIds", List.of(r.teamId()));
    principal.put("roles", c.principalRoles().stream().sorted().toList());
    input.put("principal", principal);
    input.put("configuration", configuration(c));
    input.put("facts", facts(c));
    input.put("plan", c.plan() == null ? null : plan(c.plan(), r.environment()));
    input.put("manifest", manifest(r.manifest()));
    input.put("exceptions", List.of());
    input.put("resourceExemptions", List.of());
    input.put("approvalEvidence", List.of());
    return input;
  }

  /** The final input: the same base context with the selected grants and the approval evidence added. */
  @SuppressWarnings("unchecked")
  public static Map<String, Object> finalInput(Map<String, Object> base, List<Map<String, Object>> exceptions,
                                               List<Map<String, Object>> resourceExemptions, List<Map<String, Object>> approvalEvidence) {
    Map<String, Object> input = new LinkedHashMap<>(base);
    Map<String, Object> evaluation = new LinkedHashMap<>((Map<String, Object>) base.get("evaluation"));
    evaluation.put("phase", PHASE_FINAL);
    input.put("evaluation", evaluation);
    input.put("exceptions", exceptions);
    input.put("resourceExemptions", resourceExemptions);
    input.put("approvalEvidence", approvalEvidence);
    return input;
  }

  /**
   * What both passes must agree on: the base context without the fields that legitimately differ between them
   * (phase, grants, evidence). Keys are sorted so the digest of the result is stable.
   */
  @SuppressWarnings("unchecked")
  public static Map<String, Object> comparable(Map<String, Object> input) {
    Map<String, Object> copy = new LinkedHashMap<>(input);
    Map<String, Object> evaluation = new LinkedHashMap<>((Map<String, Object>) input.get("evaluation"));
    evaluation.remove("phase");
    copy.put("evaluation", evaluation);
    copy.remove("exceptions");
    copy.remove("resourceExemptions");
    copy.remove("approvalEvidence");
    return (Map<String, Object>) sorted(copy);
  }

  private static Object sorted(Object value) {
    if (value instanceof Map<?, ?> m) {
      Map<String, Object> out = new TreeMap<>();
      m.forEach((k, v) -> out.put(String.valueOf(k), sorted(v)));
      return out;
    }
    if (value instanceof List<?> l) return l.stream().map(OpaInputAssembler::sorted).toList();
    return value;
  }

  /**
   * Team revision and status, literal prefixes, the effective limit of every limited metric with where it comes from,
   * and the policy parameters: the global policy configuration with the team's own parameters under {@code team}.
   * The shadow switches are passed apart from the parameters.
   */
  static Map<String, Object> configuration(Context c) {
    TeamConfiguration t = c.team();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("teamRevision", t.version());
    out.put("teamStatus", c.teamStatus());
    out.put("authorizedPrefixes", t.authorizedPrefixes().stream().map(p -> {
      Map<String, Object> prefix = new LinkedHashMap<>();
      prefix.put("prefix", p);
      prefix.put("resourceType", "TOPIC");
      prefix.put("scopeKey", TeamGovernance.SCOPE_GLOBAL);
      return prefix;
    }).toList());
    Map<String, Object> quotas = new TreeMap<>();
    for (TeamGovernance.EffectiveLimit limit : c.limits()) {
      Map<String, Object> q = new LinkedHashMap<>();
      q.put("scope", TeamGovernance.environmentScope(c.request().environment()));
      q.put("limit", limit.limit());
      q.put("definitionRevision", Math.max(1, limit.sourceRevision()));
      if ("TEAM_OVERRIDE".equals(limit.source())) {
        q.put("overrideId", limit.sourceId());
        q.put("overrideRevision", limit.sourceRevision());
        q.put("overrideExpiresAt", limit.validUntil() == null ? null : limit.validUntil().toString());
      }
      quotas.put(limit.metric(), q);
    }
    out.put("quotas", quotas);
    Map<String, Object> parameters = new LinkedHashMap<>(c.policyConfiguration());
    Object enforcement = parameters.remove("enforcement");
    Map<String, Object> team = new LinkedHashMap<>();
    team.put("allowedRoles", t.allowedRoles());
    team.put("environments", t.environments());
    parameters.put("team", team);
    out.put("parameters", parameters);
    out.put("enforcement", enforcement instanceof Map<?, ?> ? enforcement : Map.of());
    return out;
  }

  /**
   * Facts for the evaluation. Usage is Governance's own projection for every metric (confirmed state of the team in
   * the environment plus reservations of other plans in flight, then this change), because the Orchestrator does not
   * see those reservations; the peak of a plan's execution takes the Orchestrator's figure when it supplied one.
   * At the plan stage the per-action facts, ownership and completeness are the Orchestrator's, unchanged.
   */
  @SuppressWarnings("unchecked")
  static Map<String, Object> facts(Context c) {
    ManifestRequest r = c.request();
    Map<String, Object> planFacts = c.plan() == null ? null : c.plan().facts();
    Map<String, Object> out = new LinkedHashMap<>();
    if (c.plan() == null) {
      out.put("complete", true);
      out.put("missing", List.of());
    } else if (planFacts == null) {
      out.put("complete", false);
      out.put("missing", List.of("facts"));
    } else {
      out.put("complete", Boolean.TRUE.equals(planFacts.get("complete")));
      out.put("missing", planFacts.get("missing") instanceof List<?> l ? l : List.of());
    }
    if (c.plan() != null) {
      Map<String, Object> token = new LinkedHashMap<>();
      token.put("stateVersion", c.plan().stateVersion());
      if (c.plan().stateToken() != null) token.put("opaque", c.plan().stateToken());
      out.put("stateToken", token);
    }
    Map<String, Object> ownership = new LinkedHashMap<>();
    ownership.put("teamId", r.teamId());
    ownership.put("repositoryId", r.repositoryId());
    // Governance only knows whether the confirmed state of this repository id sits under another team, not which one.
    ownership.put("ownerTeamId", c.usage().repositoryOwnedByTeam() ? r.teamId() : "another-team");
    out.put("ownership", ownership);
    if (planFacts != null) {
      out.put("principals", planFacts.get("principals") instanceof List<?> l ? l : List.of());
      out.put("actionFacts", planFacts.get("actionFacts") instanceof Map<?, ?> m ? m : Map.of());
      out.put("unchangedResources", planFacts.get("unchangedResources") instanceof Map<?, ?> m ? m : Map.of());
    } else if (c.plan() != null) {
      out.put("actionFacts", Map.of());
    }
    Map<String, Object> orchestratorUsage = planFacts != null && planFacts.get("usage") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    Map<String, Object> usage = new TreeMap<>();
    TeamGovernance.METRIC_KEYS.forEach((metric, key) -> {
      long before = c.usage().current().get(key) + c.usage().reserved().get(key);
      long delta = c.usage().delta().get(key);
      long increase = Math.max(0, delta);
      if (orchestratorUsage.get(metric) instanceof Map<?, ?> o && o.get("before") instanceof Number b && o.get("executionPeak") instanceof Number p) {
        increase = Math.max(increase, p.longValue() - b.longValue());
      }
      Map<String, Object> u = new LinkedHashMap<>();
      u.put("scope", TeamGovernance.environmentScope(r.environment()));
      u.put("before", before);
      u.put("after", before + delta);
      u.put("executionPeak", before + increase);
      usage.put(metric, u);
    });
    out.put("usage", usage);
    out.put("resourceOwners", new TreeMap<>(c.usage().ownershipConflicts()));
    return out;
  }

  static Map<String, Object> plan(ProposedPlan plan, String environment) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("id", plan.planId());
    out.put("digest", plan.planDigest());
    List<Map<String, Object>> actions = new ArrayList<>();
    for (ProposedPlan.PlannedActionView a : plan.actions()) {
      Map<String, Object> resource = new LinkedHashMap<>();
      resource.put("type", a.resourceType());
      resource.put("key", a.effectiveResourceKey(environment));
      resource.put("name", a.resourceName());
      resource.put("incarnationId", a.incarnationId());
      Map<String, Object> action = new LinkedHashMap<>();
      action.put("actionId", a.actionId());
      action.put("operation", a.effectiveOperation());
      action.put("actionType", a.actionType());
      action.put("resource", resource);
      action.put("payload", a.payload() == null ? Map.of() : a.payload());
      action.put("dependsOn", a.dependsOn() == null ? List.of() : a.dependsOn());
      actions.add(action);
    }
    out.put("actions", actions);
    return out;
  }

  static Map<String, Object> manifest(Manifest m) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("teamId", m.teamId());
    out.put("repositoryId", m.repositoryId());
    out.put("environment", m.environment());
    out.put("topics", m.resources().topics().stream().map(t -> {
      Map<String, Object> topic = new LinkedHashMap<>();
      topic.put("name", t.name());
      topic.put("partitions", t.partitions());
      topic.put("retentionMs", t.retentionMs());
      topic.put("config", t.config() == null ? Map.of() : t.config());
      return topic;
    }).toList());
    out.put("rbac", m.resources().rbac().stream().map(OpaInputAssembler::rbac).toList());
    out.put("identityPools", m.resources().identityPools().stream().map(p -> Map.of(
        "name", p.name(), "principals", p.principals(), "rbac", p.rbac().stream().map(OpaInputAssembler::rbac).toList())).toList());
    // Resource types the contracts do not carry yet: present and empty so policies can already reference them.
    out.put("schemas", List.of());
    out.put("serviceAccounts", List.of());
    out.put("connectors", List.of());
    out.put("flinkStatements", List.of());
    return out;
  }

  private static Map<String, Object> rbac(Manifest.RbacResource r) {
    return Map.of("principal", r.principal(), "role", r.role(), "resource", r.resource());
  }
}
