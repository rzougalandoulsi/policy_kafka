package com.itland.governance.application.evaluation;

import com.itland.governance.application.approvals.ApprovalEvidenceService;
import com.itland.governance.application.policy.PolicyConfigurationService;
import com.itland.governance.application.teams.TeamConfigurationService;
import com.itland.governance.application.teams.TeamGovernanceService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.configuration.GovernanceProperties;
import com.itland.governance.configuration.Json;
import com.itland.governance.domain.decision.ApprovalRequirement;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.decision.EvaluationEvidence;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.decision.PolicyViolation;
import com.itland.governance.domain.policy.ApprovalConfiguration;
import com.itland.governance.domain.policy.PolicyRelease;
import com.itland.governance.domain.policy.PolicySnapshot;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.domain.team.TeamConfiguration;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.infrastructure.observability.GovernanceMetrics;
import com.itland.governance.infrastructure.opa.OpaClient;
import com.itland.governance.infrastructure.opa.OpaDocuments;
import com.itland.governance.infrastructure.opa.OpaException;
import com.itland.governance.infrastructure.persistence.ApprovalRepository;
import com.itland.platform.contracts.Digests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * One evaluation attempt = one {@link GovernanceDecision}, obtained in two OPA passes over the same base context
 * (input contract 3.0). The detection pass returns the raw findings; Governance then selects the grants those findings
 * could accept ({@link ExemptionResolver}) and adds the approval evidence it holds for the exact content being evaluated;
 * the final pass re-evaluates every rule with both and returns the outcome. Both passes must run on the active release,
 * on the same bundle revisions, and report a complete evaluation.
 *
 * <p>OPA decides. Governance checks the contract ({@link DecisionAggregator}) and keeps the evidence. Any failure
 * (OPA unreachable, undefined document, missing bundle, parameter or fact, revision change between the passes,
 * incoherent result) yields an ERROR decision: it never throws for policy reasons and never authorizes.
 */
@Service
public class PolicyEvaluationService {

  private static final Logger log = LoggerFactory.getLogger(PolicyEvaluationService.class);

  private final OpaClient opa;
  private final PolicyConfigurationService configurations;
  private final ExemptionResolver grants;
  private final TeamConfigurationService teams;
  private final TeamGovernanceService teamGovernance;
  private final ApprovalEvidenceService approvalEvidence;
  private final ApprovalRepository approvals;
  private final Blocking blocking;
  private final GovernanceMetrics metrics;
  private final GovernanceProperties.Opa opaProperties;
  private final String issuer;
  private final Json json;
  private final Clock clock;
  private final com.itland.governance.configuration.GovernanceLimits limits;

  public PolicyEvaluationService(OpaClient opa, PolicyConfigurationService configurations, ExemptionResolver grants,
                                 TeamConfigurationService teams, TeamGovernanceService teamGovernance,
                                 ApprovalEvidenceService approvalEvidence, ApprovalRepository approvals, Blocking blocking,
                                 GovernanceMetrics metrics, GovernanceProperties properties, Json json, Clock clock,
                                 com.itland.governance.configuration.GovernanceLimits limits) {
    this.limits = limits;
    this.opa = opa;
    this.configurations = configurations;
    this.grants = grants;
    this.teams = teams;
    this.teamGovernance = teamGovernance;
    this.approvalEvidence = approvalEvidence;
    this.approvals = approvals;
    this.blocking = blocking;
    this.metrics = metrics;
    this.opaProperties = properties.opa();
    this.issuer = properties.security() == null || properties.security().issuerUri() == null ? "governance" : properties.security().issuerUri();
    this.json = json;
    this.clock = clock;
  }

  /** What one attempt read before the first OPA call. */
  private record Prepared(PolicySnapshot snapshot, TeamConfiguration team, String teamStatus,
                          List<TeamGovernance.EffectiveLimit> limits, Instant now,
                          ApprovalEvidenceService.Evidence approvalEvidence, ApprovalConfiguration approvalDefaults) {}

  /** Evidence gathered along one attempt; whatever exists when the attempt ends is stored with the decision. */
  private static final class Trace {
    final String decisionId = "dec-" + UUID.randomUUID();
    final Instant started;
    GovernanceStage stage;
    ManifestRequest request;
    String planId;
    String digest;
    PolicySnapshot snapshot;
    Instant evaluationTime;
    String baseContextJson;
    String baseContextDigest;
    String finalInputJson;
    Map<String, Object> configurationRevisions = Map.of();
    List<Map<String, Object>> grantVersions = List.of();
    List<String> approvalEvidenceRefs = List.of();
    OpaDocuments.Answer<OpaDocuments.Detection> detection;
    OpaDocuments.Answer<OpaDocuments.Final> result;

    Trace(Instant started) {
      this.started = started;
    }
  }

  /** Stage 1: the manifest as submitted. Stage 2: the proposed plan plus the original request context. */
  public Mono<GovernanceDecision> evaluate(GovernanceStage stage, ManifestRequest request, Set<String> principalRoles, ProposedPlan plan) {
    Trace trace = new Trace(clock.instant());
    trace.stage = stage;
    trace.request = request;
    trace.planId = plan == null ? null : plan.planId();
    trace.digest = stage == GovernanceStage.REQUEST ? request.manifestDigest() : plan.planDigest();

    return blocking.call(() -> {
          Instant now = clock.instant();
          PolicySnapshot snapshot = configurations.activeSnapshot();
          TeamConfiguration team = teams.effective(request.teamId(), snapshot.configuration(), request.environment());
          String status = teamGovernance.statusOf(request.teamId()).map(Enum::name).orElse(TeamGovernance.Status.ACTIVE.name());
          List<TeamGovernance.EffectiveLimit> limits = teamGovernance.effectiveLimits(request.teamId(), request.environment(), now);
          // Approval evidence is bound to the exact content: the manifest digest at stage 1, the plan digest at stage 2.
          ApprovalEvidenceService.Evidence evidence = approvalEvidence.forTarget(request.id(), stage, trace.digest);
          return new Prepared(snapshot, team, status, limits, now, evidence, approvals.findActiveConfiguration().orElse(null));
        })
        .flatMap(prepared -> run(trace, prepared, principalRoles, plan))
        .onErrorResume(e -> {
          log.error("Policy evaluation failed for request {} stage {}", request.id(), stage, e);
          return Mono.just(error(trace, "EVALUATION_FAILED", "Evaluation failed: " + e.getMessage()));
        })
        .doOnNext(d -> {
          metrics.recordOpaEvaluation(stage.name(), d.type().name(), Duration.between(trace.started, clock.instant()));
          metrics.recordDecision(stage.name(), d.type().name());
          if (d.type() == DecisionType.ERROR) metrics.recordOpaError(stage.name(), d.evidence() == null ? null : d.evidence().errorCode());
          if (trace.finalInputJson != null && trace.detection != null) {
            metrics.recordEvaluationSize(stage.name(), bytes(trace.finalInputJson), trace.detection.result().findings().size(), trace.grantVersions.size());
          }
          d.shadowViolations().forEach(v -> metrics.recordShadowFinding(v.policyId(), "VIOLATION"));
          d.shadowApprovals().forEach(a -> metrics.recordShadowFinding(a.policyId(), "APPROVAL"));
        });
  }

  private Mono<GovernanceDecision> run(Trace trace, Prepared prepared, Set<String> principalRoles, ProposedPlan plan) {
    ManifestRequest request = trace.request;
    trace.snapshot = prepared.snapshot();
    trace.evaluationTime = prepared.now();
    PolicyRelease release = prepared.snapshot().release();
    if (opaProperties.verifyRevision() && (release == null || !release.complete(opaProperties.bundles()))) {
      Set<String> missing = release == null ? new TreeSet<>(opaProperties.bundles()) : release.missing(opaProperties.bundles());
      return Mono.just(error(trace, "NO_ACTIVE_RELEASE", "No complete ACTIVE policy release; missing bundles " + missing));
    }
    Map<String, Object> base = OpaInputAssembler.base(new OpaInputAssembler.Context(trace.decisionId, trace.stage, prepared.now(),
        release == null ? "unverified" : release.id(), request, issuer, principalRoles, prepared.team(), prepared.teamStatus(), prepared.limits(),
        withApprovalDefaults(prepared.snapshot().configuration(), prepared.approvalDefaults()), plan));
    trace.approvalEvidenceRefs = prepared.approvalEvidence().caseIds();
    trace.baseContextJson = json.write(base);
    trace.baseContextDigest = Digests.sha256(json.write(OpaInputAssembler.comparable(base)));
    trace.configurationRevisions = configurationRevisions(prepared.snapshot(), prepared.team(), prepared.limits(), prepared.approvalDefaults());
    String tooLarge = inputTooLarge("detection", trace.baseContextJson);
    if (tooLarge != null) return Mono.just(error(trace, "EVALUATION_INPUT_TOO_LARGE", tooLarge));

    return timed(trace, "detection", opa.detect(base))
        .flatMap(detection -> {
          trace.detection = detection;
          // More findings than the limit is an error of this attempt: a shortened list would hide findings from the decision.
          if (detection.result().findings() != null && detection.result().findings().size() > limits.maxFindings()) {
            metrics.recordLimitExceeded("findings");
            return Mono.just(error(trace, "FINDINGS_LIMIT_EXCEEDED", "The detection pass returned " + detection.result().findings().size()
                + " findings; the limit is " + limits.maxFindings() + " (governance.limits.max-findings)"));
          }
          String refusal = refuse("detection", detection.result().contractVersion(), detection.result().evaluationComplete(),
              detection.result().missingContext(), detection, release);
          if (refusal != null) return Mono.just(error(trace, code(detection.result().evaluationComplete()), refusal));

          // Only the grants a detected finding could accept go into the final input: one lookup, outside any transaction.
          return blocking.call(() -> grants.select(request, detection.result().findings(), plan, prepared.now())).flatMap(selection -> {
            trace.grantVersions = selection.versions();
            Map<String, Object> finalInput = OpaInputAssembler.finalInput(base, selection.exceptions(), selection.resourceExemptions(),
                prepared.approvalEvidence().entries());
            trace.finalInputJson = json.write(finalInput);
            if (!trace.baseContextDigest.equals(Digests.sha256(json.write(OpaInputAssembler.comparable(finalInput))))) {
              return Mono.just(error(trace, "CONTEXT_CHANGED", "The final input does not carry the base context of the detection pass"));
            }
            String finalTooLarge = inputTooLarge("final", trace.finalInputJson);
            if (finalTooLarge != null) return Mono.just(error(trace, "EVALUATION_INPUT_TOO_LARGE", finalTooLarge));
            return timed(trace, "final", opa.decide(finalInput)).map(result -> {
              trace.result = result;
              return conclude(trace, release, selection.supplied());
            });
          });
        })
        .onErrorResume(OpaException.class, e -> {
          log.warn("OPA evaluation failed for request {} stage {}: {}", request.id(), trace.stage, e.getMessage());
          return Mono.just(error(trace, e.code(), e.getMessage()));
        });
  }

  private <T> Mono<T> timed(Trace trace, String pass, Mono<T> query) {
    return Mono.defer(() -> {
      Instant started = clock.instant();
      return query
          .doOnSuccess(x -> metrics.recordOpaPass(trace.stage.name(), pass, true, Duration.between(started, clock.instant())))
          .doOnError(e -> metrics.recordOpaPass(trace.stage.name(), pass, false, Duration.between(started, clock.instant())));
    });
  }

  private static long bytes(String jsonText) {
    return jsonText.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
  }

  /** Why the input of one pass cannot be sent, or null. */
  private String inputTooLarge(String pass, String inputJson) {
    long size = bytes(inputJson);
    if (size <= limits.maxEvaluationInputBytes()) return null;
    metrics.recordLimitExceeded("evaluation-input");
    return "The input of the " + pass + " pass is " + size + " bytes; the limit is " + limits.maxEvaluationInputBytes()
        + " (governance.limits.max-evaluation-input-size)";
  }

  private static String code(Boolean evaluationComplete) {
    return Boolean.TRUE.equals(evaluationComplete) ? "POLICY_RELEASE_MISMATCH" : "EVALUATION_INCOMPLETE";
  }

  /** Why one pass cannot be used, or null: unsupported contract, a bundle revision other than the active release, missing context. */
  private String refuse(String pass, Integer contractVersion, Boolean evaluationComplete, List<String> missingContext,
                        OpaDocuments.Answer<?> answer, PolicyRelease release) {
    String major = String.valueOf(contractVersion);
    if (contractVersion == null || !opaProperties.supportedContractMajors().contains(major)) {
      return "Policy contract " + major + " of the " + pass + " result is not supported by this Governance build (accepts "
          + opaProperties.supportedContractMajors() + ")";
    }
    if (opaProperties.verifyRevision()) {
      for (String name : opaProperties.bundles()) {
        String expected = release.revisions().get(name);
        String loaded = answer.bundleRevision(name);
        if (!expected.equals(loaded)) return "Policy revision mismatch for bundle " + name + " in the " + pass + " pass: active=" + expected + " opa=" + loaded;
      }
    }
    if (!Boolean.TRUE.equals(evaluationComplete)) {
      return "Policy evaluation incomplete (" + pass + " pass): missing " + missingContext;
    }
    return null;
  }

  private GovernanceDecision conclude(Trace trace, PolicyRelease release, List<DecisionAggregator.SuppliedGrant> supplied) {
    OpaDocuments.Detection detection = trace.detection.result();
    OpaDocuments.Final result = trace.result.result();
    String refusal = refuse("final", result.contractVersion(), result.evaluationComplete(), result.missingContext(), trace.result, release);
    if (refusal != null) return error(trace, code(result.evaluationComplete()), refusal);
    if (!trace.detection.bundleRevisions().equals(trace.result.bundleRevisions())) {
      return error(trace, "POLICY_RELEASE_CHANGED", "Bundle revisions changed between the two passes: detection " + trace.detection.bundleRevisions()
          + ", final " + trace.result.bundleRevisions());
    }
    List<EvaluationEvidence.Finding> findings;
    try {
      findings = DecisionAggregator.validate(OpaInputAssembler.stageName(trace.stage), detection, result, supplied);
    } catch (DecisionAggregator.ContractViolation e) {
      return error(trace, "RESULT_CONTRACT_VIOLATION", "OPA result is not coherent: " + e.getMessage());
    }
    DecisionType type = DecisionType.valueOf(result.outcome());

    Map<String, OpaDocuments.Finding> byKey = new LinkedHashMap<>();
    detection.findings().forEach(f -> byKey.put(f.findingKey(), f));
    List<PolicyViolation> violations = new ArrayList<>();
    List<ApprovalRequirement> approvals = new ArrayList<>();
    Set<String> matched = new TreeSet<>();
    Set<String> applied = new TreeSet<>();
    for (EvaluationEvidence.Finding f : findings) {
      OpaDocuments.Finding raw = byKey.get(f.findingKey());
      matched.add(f.policyId());
      String resourceType = f.resourceType() == null ? "" : f.resourceType();
      String resourceName = resourceName(raw);
      if ("REQUIRE_APPROVAL".equals(f.effect())) {
        if (!EvaluationEvidence.APPROVAL_SATISFIED.equals(f.disposition())) {
          approvals.add(new ApprovalRequirement(f.policyId(), f.message(), resourceType, resourceName, raw.enforcement()));
        }
        continue;
      }
      boolean exemptable = !raw.grantKindsAccepted().isEmpty();
      boolean exempted = EvaluationEvidence.EXEMPTED.equals(f.disposition());
      if (exempted) applied.add(f.grantId());
      violations.add(new PolicyViolation(f.policyId(), exemptable ? PolicyViolation.DENY : PolicyViolation.HARD_DENY, f.message(), resourceType,
          resourceName, exemptable, exempted, exempted ? f.grantId() : null, raw.enforcement(), f.disposition(), f.findingKey()));
    }
    violations.sort(Comparator.comparing(PolicyViolation::policyId).thenComparing(PolicyViolation::resourceName));
    approvals.sort(Comparator.comparing(ApprovalRequirement::policyId).thenComparing(ApprovalRequirement::resourceName));

    String requirements = json.write(result.approvalRequirements());
    EvaluationEvidence evidence = new EvaluationEvidence(trace.evaluationTime, EvaluationEvidence.COMPLETED, null, trace.baseContextJson,
        trace.baseContextDigest, trace.finalInputJson, trace.detection.rawResult(), trace.result.rawResult(), trace.detection.bundleRevisions(),
        trace.result.bundleRevisions(), trace.detection.opaDecisionId(), trace.result.opaDecisionId(), trace.configurationRevisions,
        trace.grantVersions, findings, requirements, result.approvalRequirements().isEmpty() ? null : Digests.sha256(requirements),
        trace.approvalEvidenceRefs);
    return new GovernanceDecision(trace.decisionId, trace.request.id(), trace.planId, trace.stage, type,
        release == null ? "" : release.id(), release == null ? Map.of() : release.revisions(), trace.snapshot.configurationVersion(), trace.digest,
        List.copyOf(matched), violations, approvals, List.copyOf(applied), null,
        Duration.between(trace.started, clock.instant()).toMillis(), clock.instant(), evidence);
  }

  /** Subject name as the API and the exception selectors show it; quota metrics keep the key the API has always used. */
  private static String resourceName(OpaDocuments.Finding f) {
    String name = f.resourceName();
    if ("QUOTA".equals(f.resourceType())) return TeamGovernance.METRIC_KEYS.getOrDefault(name, name);
    return name == null ? "" : name;
  }

  /**
   * Final authorization check (data model 15.3, step 4): what the decision read, read again. Returns what differs:
   * the policy release, or a configuration revision (policy parameters, team profile, a quota limit's source or
   * revision, the approver settings). Call it in the authorizing transaction with the team row locked, so that a
   * concurrent administrative change either is seen here or waits for the authorization to commit.
   */
  public java.util.Optional<String> configurationChangedSince(GovernanceDecision decision, ManifestRequest request) {
    EvaluationEvidence evidence = decision.evidence();
    if (evidence == null || evidence.configurationRevisions() == null || evidence.configurationRevisions().isEmpty()) return java.util.Optional.empty();
    Instant now = clock.instant();
    PolicySnapshot snapshot = configurations.activeSnapshot();
    String release = snapshot.release() == null ? "" : snapshot.release().id();
    if (opaProperties.verifyRevision() && !release.equals(decision.policyRevision())) {
      return java.util.Optional.of("Policy release (decided on " + decision.policyRevision() + ", active " + release + ")");
    }
    TeamConfiguration team = teams.effective(request.teamId(), snapshot.configuration(), request.environment());
    Map<String, Object> current = configurationRevisions(snapshot, team, teamGovernance.effectiveLimits(request.teamId(), request.environment(), now),
        approvals.findActiveConfiguration().orElse(null));
    if (current.equals(evidence.configurationRevisions())) return java.util.Optional.empty();
    List<String> differing = current.keySet().stream().filter(k -> !java.util.Objects.equals(current.get(k), evidence.configurationRevisions().get(k))).toList();
    return java.util.Optional.of("Configuration " + differing);
  }

  private Map<String, Object> configurationRevisions(PolicySnapshot snapshot, TeamConfiguration team, List<TeamGovernance.EffectiveLimit> limits,
                                                     ApprovalConfiguration approvalDefaults) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("policyConfiguration", snapshot.configurationVersion());
    out.put("team", team.version());
    out.put("teamSource", team.source());
    Map<String, Object> quotas = new TreeMap<>();
    for (TeamGovernance.EffectiveLimit limit : limits) {
      Map<String, Object> q = new LinkedHashMap<>();
      q.put("source", limit.source());
      q.put("id", limit.sourceId());
      q.put("revision", limit.sourceRevision());
      quotas.put(limit.metric(), q);
    }
    out.put("quotas", quotas);
    if (approvalDefaults != null) out.put("approvalConfiguration", approvalDefaults.version());
    return out;
  }

  /**
   * The policies build each approval requirement from {@code approvals.requirements[policyId]} over
   * {@code approvals.defaults}. The defaults are the active approval configuration (approver roles, quorum,
   * separation of duties, deadline) unless the policy configuration already sets them.
   */
  @SuppressWarnings("unchecked")
  static Map<String, Object> withApprovalDefaults(Map<String, Object> configuration, ApprovalConfiguration defaults) {
    if (defaults == null || !(configuration.get("approvals") instanceof Map<?, ?> section) || section.containsKey("defaults")) return configuration;
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("eligibleGroups", defaults.approverRoles());
    values.put("quorum", defaults.requiredApprovals());
    values.put("requesterMayApprove", !defaults.separationOfDuties());
    values.put("expiresAfterSeconds", defaults.ttlHours() * 3600);
    Map<String, Object> approvalsSection = new LinkedHashMap<>((Map<String, Object>) section);
    approvalsSection.put("defaults", values);
    Map<String, Object> out = new LinkedHashMap<>(configuration);
    out.put("approvals", approvalsSection);
    return out;
  }

  private GovernanceDecision error(Trace trace, String code, String message) {
    PolicyRelease release = trace.snapshot == null ? null : trace.snapshot.release();
    EvaluationEvidence evidence = new EvaluationEvidence(trace.evaluationTime == null ? trace.started : trace.evaluationTime, EvaluationEvidence.FAILED, code,
        trace.baseContextJson, trace.baseContextDigest, trace.finalInputJson, trace.detection == null ? null : trace.detection.rawResult(),
        trace.result == null ? null : trace.result.rawResult(), trace.detection == null ? Map.of() : trace.detection.bundleRevisions(),
        trace.result == null ? Map.of() : trace.result.bundleRevisions(), trace.detection == null ? null : trace.detection.opaDecisionId(),
        trace.result == null ? null : trace.result.opaDecisionId(), trace.configurationRevisions, trace.grantVersions, List.of(), null, null,
        trace.approvalEvidenceRefs);
    return new GovernanceDecision(trace.decisionId, trace.request.id(), trace.planId, trace.stage, DecisionType.ERROR,
        release == null ? "" : release.id(), release == null ? Map.of() : release.revisions(),
        trace.snapshot == null ? 0 : trace.snapshot.configurationVersion(), trace.digest, List.of(), List.of(), List.of(), List.of(), message,
        Duration.between(trace.started, clock.instant()).toMillis(), clock.instant(), evidence);
  }
}
