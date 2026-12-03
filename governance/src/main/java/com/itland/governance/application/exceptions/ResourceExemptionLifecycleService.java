package com.itland.governance.application.exceptions;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.work.WorkHandler;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.configuration.Json;
import com.itland.governance.domain.exception.ResourceExemption;
import com.itland.governance.domain.execution.ExecutionAuthorization;
import com.itland.governance.domain.request.RequestArtifact;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.kafka.AvroJson;
import com.itland.governance.infrastructure.persistence.ExecutionAuthorizationRepository;
import com.itland.governance.infrastructure.persistence.PolicyEvaluationRepository;
import com.itland.governance.infrastructure.persistence.RequestArtifactRepository;
import com.itland.governance.infrastructure.persistence.ResourceExemptionRepository;
import com.itland.platform.avro.ActionResult;
import com.itland.platform.avro.ManifestCompletedPayload;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.ManifestFailedPayload;
import com.itland.platform.avro.PlanStatusPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tightens and ends resource exemptions from confirmed execution results (data model 7.6), as durable work scheduled
 * with the result. Nothing is compared against a policy here. The evaluation that authorized the plan proposed each
 * transition with the fact that must be confirmed first (the action, the resource lifetime and, for a bound, the
 * resulting value); this service checks that fact in what the backend reported and then applies the transition:
 *
 * <ul>
 *   <li>per action: an action that failed or whose outcome is unknown changes nothing, whatever the other actions of
 *       the plan did;</li>
 *   <li>against the revision the evaluation saw: a rule changed since is left alone;</li>
 *   <li>one way only: a bound moves towards the limit, never away; a remediated or retired rule never reopens. A late
 *       or repeated result therefore cannot loosen anything.</li>
 * </ul>
 *
 * An approval, a plan and an ALLOW decision are not evidence of execution; only the per-action results are.
 */
@Component
public class ResourceExemptionLifecycleService implements WorkHandler {

  private static final Logger log = LoggerFactory.getLogger(ResourceExemptionLifecycleService.class);

  private final ResourceExemptionRepository exemptions;
  private final ExecutionAuthorizationRepository authorizations;
  private final PolicyEvaluationRepository evaluations;
  private final RequestArtifactRepository artifacts;
  private final AuditService audit;
  private final Blocking blocking;
  private final Json json;
  private final Clock clock;

  public ResourceExemptionLifecycleService(ResourceExemptionRepository exemptions, ExecutionAuthorizationRepository authorizations,
                                           PolicyEvaluationRepository evaluations, RequestArtifactRepository artifacts, AuditService audit,
                                           Blocking blocking, Json json, Clock clock) {
    this.exemptions = exemptions;
    this.authorizations = authorizations;
    this.evaluations = evaluations;
    this.artifacts = artifacts;
    this.audit = audit;
    this.blocking = blocking;
    this.json = json;
    this.clock = clock;
  }

  public static String workKey(String artifactId) {
    return "RECONCILE_EXEMPTIONS:" + artifactId;
  }

  @Override
  public WorkItem.Type type() {
    return WorkItem.Type.RECONCILE_EXEMPTIONS;
  }

  @Override
  public void handle(WorkItem item) {
    String artifactId = String.valueOf(item.subject().get("executionResultArtifactId"));
    String planId = String.valueOf(item.subject().get("planId"));
    blocking.transactionalVoid(() -> reconcile(item.requestId(), planId, artifactId));
  }

  /** Applies what the execution result confirms. One transaction; running it again changes nothing more. */
  @SuppressWarnings("unchecked")
  public int reconcile(String requestId, String planId, String executionResultArtifactId) {
    Optional<ExecutionAuthorization> authorization = authorizations.findLatestByPlan(planId);
    if (authorization.isEmpty()) return 0; // executed before the authorization ledger existed: no evaluation to read proposals from
    Optional<String> finalResult = evaluations.finalResult(authorization.get().evaluationId());
    if (finalResult.isEmpty()) return 0;
    Object proposed = json.readMap(finalResult.get()).get("proposedExemptionUpdates");
    if (!(proposed instanceof List<?> updates) || updates.isEmpty()) return 0;
    RequestArtifact artifact = artifacts.findById(executionResultArtifactId).orElseThrow();
    Outcome outcome = outcome(artifact);
    int applied = 0;
    for (Object u : updates) {
      if (u instanceof Map<?, ?> update && apply(requestId, planId, (Map<String, Object>) update, outcome, executionResultArtifactId)) applied++;
    }
    return applied;
  }

  private record Outcome(List<ActionResult> results, String stateToken) {
    ActionResult of(String actionId) {
      return results.stream().filter(r -> actionId.equals(r.getActionId())).findFirst().orElse(null);
    }
  }

  private static Outcome outcome(RequestArtifact artifact) {
    ManifestEvent event = AvroJson.decode(ManifestEvent.class.getName(), artifact.payload());
    return switch (event.getPayload()) {
      case ManifestCompletedPayload p -> new Outcome(p.getResults(), p.getResultingStateToken());
      case ManifestFailedPayload p -> new Outcome(p.getResults(), p.getResultingStateToken());
      case PlanStatusPayload p -> new Outcome(p.getResults(), p.getCurrentStateToken());
      default -> new Outcome(List.of(), null);
    };
  }

  @SuppressWarnings("unchecked")
  private boolean apply(String requestId, String planId, Map<String, Object> update, Outcome outcome, String evidence) {
    String ruleId = String.valueOf(update.get("grantId"));
    String transition = String.valueOf(update.get("transition"));
    long expectedRevision = update.get("grantRevision") instanceof Number n ? n.longValue() : -1;
    Map<String, Object> confirmWhen = update.get("confirmWhen") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    String actionId = String.valueOf(confirmWhen.get("actionId"));

    ActionResult result = outcome.of(actionId);
    if (result == null) return skipped(requestId, ruleId, transition, actionId, "NO_RESULT_FOR_ACTION");
    if (!succeeded(result)) return skipped(requestId, ruleId, transition, actionId, "ACTION_" + status(result));
    Object lifetime = confirmWhen.get("incarnationId");
    if (lifetime != null && !"RETIRED".equals(transition) && !lifetime.equals(result.getIncarnationId())) {
      return skipped(requestId, ruleId, transition, actionId, "ANOTHER_INCARNATION");
    }

    Optional<ResourceExemption.Candidate> locked = exemptions.lockRule(ruleId);
    if (locked.isEmpty()) return skipped(requestId, ruleId, transition, actionId, "RULE_NOT_FOUND");
    ResourceExemption.Rule rule = locked.get().rule();
    ResourceExemption exemption = locked.get().exemption();
    if (!"ACTIVE".equals(rule.status())) return false; // already closed (this result was applied before, or the rule was revoked): nothing to do
    if (lifetime != null && !lifetime.equals(exemption.incarnationId())) return skipped(requestId, ruleId, transition, actionId, "ANOTHER_INCARNATION");
    if (rule.revision() != expectedRevision) return skipped(requestId, ruleId, transition, actionId, "RULE_CHANGED_SINCE_EVALUATION");

    Instant now = clock.instant();
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("ruleId", ruleId);
    details.put("exemptionId", exemption.id());
    details.put("planId", planId);
    details.put("actionId", actionId);
    details.put("evidenceArtifactId", evidence);
    details.put("policyId", rule.policyId());
    details.put("propertyPath", rule.propertyPath());
    switch (transition) {
      case "TIGHTEN" -> {
        Object value = update.get("newToleratedCondition");
        Object confirmed = confirmedValue(result, String.valueOf(confirmWhen.get("propertyPath")));
        if (!sameValue(confirmed, confirmWhen.get("value"))) return skipped(requestId, ruleId, transition, actionId, "CONFIRMED_VALUE_DIFFERS");
        if (!tighter(rule.comparisonStrategy(), rule.toleratedCondition(), value)) return skipped(requestId, ruleId, transition, actionId, "NOT_A_TIGHTENING");
        if (!exemptions.tighten(ruleId, expectedRevision, value, evidence, outcome.stateToken(), now)) return false;
        details.put("from", rule.toleratedCondition());
        details.put("to", value);
        audit.record("system", "RESOURCE_EXEMPTION_TIGHTENED", "resource_exemption", exemption.id(), requestId, details);
      }
      case "REMEDIATED", "RETIRED" -> {
        if (!exemptions.closeRule(ruleId, expectedRevision, transition, evidence, outcome.stateToken(), now)) return false;
        boolean retired = exemptions.retireWhenNoRuleIsLeft(exemption.id(), now);
        details.put("exemptionRetired", retired);
        audit.record("system", "RETIRED".equals(transition) ? "RESOURCE_EXEMPTION_RULE_RETIRED" : "RESOURCE_EXEMPTION_RULE_REMEDIATED", "resource_exemption",
            exemption.id(), requestId, details);
      }
      default -> {
        return skipped(requestId, ruleId, transition, actionId, "UNKNOWN_TRANSITION");
      }
    }
    log.info("Exemption rule {} of {} {}: {} confirmed by action {} of plan {}", ruleId, exemption.resourceType(), exemption.resourceKey(), transition,
        actionId, planId);
    return true;
  }

  private boolean skipped(String requestId, String ruleId, String transition, String actionId, String reason) {
    log.info("Exemption rule {}: proposed {} not applied ({}, action {})", ruleId, transition, reason, actionId);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("ruleId", ruleId);
    details.put("transition", transition);
    details.put("actionId", actionId);
    details.put("reason", reason);
    audit.record("system", "RESOURCE_EXEMPTION_UPDATE_NOT_CONFIRMED", "resource_exemption_rule", ruleId, requestId, details);
    return false;
  }

  private static boolean succeeded(ActionResult r) {
    return "SUCCEEDED".equals(status(r));
  }

  /** Version 1 results carry only the success flag. */
  private static String status(ActionResult r) {
    String status = r.getStatus();
    return status == null || status.isBlank() ? (r.getSuccess() ? "SUCCEEDED" : "FAILED") : status;
  }

  /** The value the backend confirms at a JSON Pointer of the resource state it reported; null when it reported none. */
  private Object confirmedValue(ActionResult result, String pointer) {
    if (result.getConfirmedState() == null || pointer == null || !pointer.startsWith("/")) return null;
    Object node = json.readMap(result.getConfirmedState());
    for (String segment : pointer.substring(1).split("/")) {
      if (!(node instanceof Map<?, ?> m)) return null;
      node = m.get(segment.replace("~1", "/").replace("~0", "~"));
    }
    return node;
  }

  private static BigDecimal number(Object value) {
    try {
      return value == null ? null : new BigDecimal(String.valueOf(value).trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** Equal as numbers when both are numeric (a backend reports configuration values as text), else equal as text. */
  static boolean sameValue(Object confirmed, Object expected) {
    if (confirmed == null || expected == null) return false;
    BigDecimal a = number(confirmed);
    BigDecimal b = number(expected);
    return a != null && b != null ? a.compareTo(b) == 0 : String.valueOf(confirmed).equals(String.valueOf(expected));
  }

  /** The direction the strategy allows a bound to move in; equality is not a change. Not a policy comparison. */
  static boolean tighter(String strategy, Object current, Object proposed) {
    BigDecimal from = number(current);
    BigDecimal to = number(proposed);
    if (from == null || to == null) return false;
    return switch (strategy) {
      case "MAXIMUM_BOUND" -> to.compareTo(from) < 0;
      case "MINIMUM_BOUND" -> to.compareTo(from) > 0;
      default -> false;
    };
  }
}
