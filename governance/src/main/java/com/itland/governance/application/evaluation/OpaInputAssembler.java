package com.itland.governance.application.evaluation;

import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.manifest.Manifest;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.domain.team.TeamConfiguration;
import com.itland.governance.domain.team.TeamGovernance;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Builds the trusted OPA input (contract 4.0, see contracts/opa/v4/input.schema.json). Principal, team configuration,
 * quotas, facts, grants and policy parameters always come from Governance's own sources (JWT, database, the correlated
 * Orchestrator response); nothing privileged is ever copied from the client request body. The evaluation time is set
 * once per attempt so both passes and every time-based rule see the same instant.
 *
 * <p>The base context is what both passes share. The final input is the base context plus the grants Governance
 * selected after detection and the approval evidence it holds.
 */
public final class OpaInputAssembler {

  public static final int CONTRACT_VERSION = 4;
  public static final String STAGE_MANIFEST = "MANIFEST";
  public static final String STAGE_PLAN = "ACTION_PLAN";
  public static final String PHASE_DETECT = "DETECT";
  public static final String PHASE_FINAL = "FINAL";

  private OpaInputAssembler() {}

  /** Everything one evaluation attempt reads, resolved before the first OPA call. */
  public record Context(String evaluationId, GovernanceStage stage, Instant time, String expectedPolicyRelease, ManifestRequest request,
                        String issuer, Set<String> principalRoles, TeamConfiguration team, String teamStatus,
                        List<TeamGovernance.EffectiveLimit> limits, Map<String, Object> policyConfiguration, ProposedPlan plan) {}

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
   * Facts for the evaluation: what the Orchestrator reported with the plan, unchanged. Ownership of the repository,
   * owners of the resources the plan creates, the principals and the team's usage per metric (before, after and at
   * the peak of the execution) are its facts; Governance adds none and keeps no copy of the resource state. An action
   * comes with no state of its resource: what it sets is in its payload. While the manifest is admitted there is no plan and therefore none of these facts:
   * the rules that need them decide at the plan stage, where a limit without its usage fact is missing context.
   */
  @SuppressWarnings("unchecked")
  static Map<String, Object> facts(Context c) {
    Map<String, Object> planFacts = c.plan() == null ? null : c.plan().facts();
    Map<String, Object> out = new LinkedHashMap<>();
    if (c.plan() == null) {
      out.put("complete", true);
      out.put("missing", List.of());
      out.put("usage", Map.of());
      out.put("resourceOwners", Map.of());
      return out;
    }
    if (planFacts == null) {
      out.put("complete", false);
      out.put("missing", List.of("facts"));
    } else {
      out.put("complete", Boolean.TRUE.equals(planFacts.get("complete")));
      out.put("missing", planFacts.get("missing") instanceof List<?> l ? l : List.of());
    }
    Map<String, Object> token = new LinkedHashMap<>();
    token.put("stateVersion", c.plan().stateVersion());
    if (c.plan().stateToken() != null) token.put("opaque", c.plan().stateToken());
    out.put("stateToken", token);
    // The contract wants the repository identity at the plan stage; the owner is only ever what the Orchestrator said.
    Map<String, Object> unknownOwner = new LinkedHashMap<>();
    unknownOwner.put("teamId", c.request().teamId());
    unknownOwner.put("repositoryId", c.request().repositoryId());
    unknownOwner.put("ownerTeamId", null);
    if (planFacts == null) {
      out.put("ownership", unknownOwner);
      out.put("usage", Map.of());
      out.put("resourceOwners", Map.of());
      return out;
    }
    out.put("ownership", planFacts.get("ownership") instanceof Map<?, ?> ownership ? ownership : unknownOwner);
    out.put("principals", planFacts.get("principals") instanceof List<?> l ? l : List.of());
    out.put("unchangedResources", planFacts.get("unchangedResources") instanceof Map<?, ?> m ? m : Map.of());
    out.put("usage", planFacts.get("usage") instanceof Map<?, ?> m ? new TreeMap<>((Map<String, Object>) m) : Map.of());
    out.put("resourceOwners", planFacts.get("resourceOwners") instanceof Map<?, ?> m ? new TreeMap<>((Map<String, Object>) m) : Map.of());
    return out;
  }

  static Map<String, Object> plan(ProposedPlan plan, String environment) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("id", plan.planId());
    out.put("digest", plan.planDigest());
    List<Map<String, Object>> actions = new ArrayList<>();
    for (ProposedPlan.PlannedActionView a : plan.actions()) {
      Map<String, Object> resource = new LinkedHashMap<>();
      resource.put("key", a.effectiveResourceKey(environment));
      resource.put("name", a.resourceName());
      resource.put("incarnationId", a.incarnationId());
      Map<String, Object> action = new LinkedHashMap<>();
      action.put("actionId", a.actionId());
      action.put("operation", a.effectiveOperation());
      action.put("actionType", a.actionType());
      action.put("resource", resource);
      // The payload names the resource type. A record stored before that carries it beside the payload; an action
      // that names none is left without, which the contract and the policies report.
      Map<String, Object> payload = new LinkedHashMap<>();
      if (a.effectiveResourceType() != null) payload.put(ProposedPlan.PlannedActionView.RESOURCE_TYPE, a.effectiveResourceType());
      if (a.payload() != null) a.payload().forEach(payload::putIfAbsent);
      action.put("payload", payload);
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
