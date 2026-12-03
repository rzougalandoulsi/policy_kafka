package com.itland.governance.application.lifecycle;

import com.itland.governance.domain.usage.UsageSnapshot;
import com.itland.governance.configuration.Json;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.request.RequestArtifact;
import com.itland.governance.domain.request.RequestMode;
import com.itland.governance.domain.request.RequestPlan;
import com.itland.governance.infrastructure.kafka.AvroJson;
import com.itland.governance.infrastructure.persistence.RequestArtifactRepository;
import com.itland.governance.infrastructure.persistence.RequestPlanRepository;
import java.time.Instant;
import com.itland.governance.application.approvals.workflow.ApprovalWorkflowService;
import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.evaluation.PolicyEvaluationService;
import com.itland.governance.application.usage.QuotaReservationService;
import com.itland.governance.application.usage.UsageMath;
import com.itland.governance.infrastructure.persistence.RepositoryUsageRepository;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.domain.request.RequestLifecycle;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.kafka.ManifestCommandPublisher;
import com.itland.governance.infrastructure.persistence.DecisionRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.ProposedPlanRepository;
import com.itland.platform.avro.ManifestCompletedPayload;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.ManifestFailedPayload;
import com.itland.platform.avro.ManifestRejectedPayload;
import com.itland.platform.avro.PlanProposedPayload;
import com.itland.platform.avro.PlannedAction;
import com.itland.platform.contracts.Digests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Applies Orchestrator events to the request lifecycle. Runs inside the inbox transaction on a worker thread.
 * PLAN_PROPOSED triggers Stage 2 evaluation; terminal events close the request. Anything that does not fit the
 * current state (replays, late or out-of-order events) is ignored and recorded, never applied.
 */
@Service
public class ManifestEventHandler {

  private static final Logger log = LoggerFactory.getLogger(ManifestEventHandler.class);
  private static final Duration EVALUATION_TIMEOUT = Duration.ofSeconds(30);

  public record Outcome(String code, boolean ignored) {
    public static Outcome ok(String code) { return new Outcome(code, false); }
    public static Outcome ignored(String code) { return new Outcome(code, true); }
  }

  /** Transient failure: the inbox entry will be retried with backoff. */
  public static class RetryableException extends RuntimeException {
    public RetryableException(String message) { super(message); }
  }

  private final ManifestRequestRepository requests;
  private final ProposedPlanRepository plans;
  private final DecisionRepository decisions;
  private final PolicyEvaluationService evaluation;
  private final ApprovalWorkflowService approvals;
  private final ManifestCommandPublisher publisher;
  private final QuotaReservationService reservations;
  private final RepositoryUsageRepository usage;
  private final AuditService audit;
  private final Clock clock;
  private final RequestArtifactRepository artifacts;
  private final RequestPlanRepository requestPlans;
  private final Json json;
  private final com.itland.governance.application.usage.UsageProjector usageProjector;
  private final int maxPlanAttempts;
  private final com.itland.governance.application.teams.TeamRegistrationService registrations;
  private final com.itland.governance.application.exceptions.GrantFreshnessGuard grantGuard;
  private final com.itland.governance.application.execution.ExecutionCoordinator execution;
  private final com.itland.governance.infrastructure.persistence.WorkItemRepository work;

  public ManifestEventHandler(ManifestRequestRepository requests, ProposedPlanRepository plans, DecisionRepository decisions,
                              PolicyEvaluationService evaluation, ApprovalWorkflowService approvals, ManifestCommandPublisher publisher,
                              QuotaReservationService reservations, RepositoryUsageRepository usage, AuditService audit, Clock clock,
                              RequestArtifactRepository artifacts, RequestPlanRepository requestPlans, Json json,
                              com.itland.governance.application.usage.UsageProjector usageProjector,
                              com.itland.governance.configuration.GovernanceProperties properties,
                              com.itland.governance.application.teams.TeamRegistrationService registrations,
                              com.itland.governance.application.exceptions.GrantFreshnessGuard grantGuard,
                              com.itland.governance.application.execution.ExecutionCoordinator execution,
                              com.itland.governance.infrastructure.persistence.WorkItemRepository work) {
    this.work = work;
    this.execution = execution;
    this.registrations = registrations;
    this.grantGuard = grantGuard;
    this.usageProjector = usageProjector;
    this.maxPlanAttempts = properties.workflow().maxPlanAttempts();
    this.requests = requests;
    this.plans = plans;
    this.decisions = decisions;
    this.evaluation = evaluation;
    this.approvals = approvals;
    this.publisher = publisher;
    this.reservations = reservations;
    this.usage = usage;
    this.audit = audit;
    this.clock = clock;
    this.artifacts = artifacts;
    this.requestPlans = requestPlans;
    this.json = json;
  }

  /** Applies an event that needs no policy evaluation (execution results, backend rejections). Caller's transaction. */
  public Outcome handle(ManifestEvent event) {
    if (event.getPayload() instanceof PlanProposedPayload) {
      throw new IllegalArgumentException("PLAN_PROPOSED goes through preparePlan, evaluatePlan and completePlan");
    }
    Optional<ManifestRequest> maybe = requests.findById(event.getRequestId());
    if (maybe.isEmpty()) {
      log.warn("Event {} refers to unknown request {}", event.getEventType(), event.getRequestId());
      return Outcome.ignored("UNKNOWN_REQUEST");
    }
    ManifestRequest request = maybe.get();
    if (event.getStateVersion() != null) {
      plans.recordStateVersion(request.teamId(), request.repositoryId(), request.environment(), event.getStateVersion(), clock.instant());
    }
    return switch (event.getEventType()) {
      case MANIFEST_COMPLETED -> terminal(request, event, RequestStatus.COMPLETED, "Executed: " + ((ManifestCompletedPayload) event.getPayload()).getResults().size() + " actions");
      case MANIFEST_FAILED -> terminal(request, event, RequestStatus.FAILED, ((ManifestFailedPayload) event.getPayload()).getReasonCode() + ": " + ((ManifestFailedPayload) event.getPayload()).getMessage());
      case MANIFEST_REJECTED -> {
        ManifestRejectedPayload p = (ManifestRejectedPayload) event.getPayload();
        boolean stale = "STALE_PLAN".equals(p.getReasonCode());
        if (stale && replannable(request, event)) yield replan(request, event, p.getMessage());
        yield terminal(request, event, stale ? RequestStatus.STALE_PLAN : RequestStatus.REJECTED_BY_ORCHESTRATOR, p.getReasonCode() + ": " + p.getMessage());
      }
      case TEAM_REGISTERED -> registrations.onRegistered(request, event);
      case PLAN_STALE -> {
        // The backend refused the execution command before dispatching anything: the state moved, the plan's validity
        // passed, or a newer owner of the team slot was seen.
        com.itland.platform.avro.PlanStalePayload p = (com.itland.platform.avro.PlanStalePayload) event.getPayload();
        if (replannable(request, event)) yield replan(request, event, p.getReasonCode() + ": " + p.getMessage());
        yield terminal(request, event, RequestStatus.STALE_PLAN, p.getReasonCode() + ": " + p.getMessage());
      }
      case EXECUTION_STARTED -> started(request, event);
      case PLAN_STATUS -> planStatus(request, event);
      default -> Outcome.ignored("UNSUPPORTED_EVENT_TYPE");
    };
  }

  /** The backend acknowledged the execution command: the request is EXECUTING and only a confirmed outcome ends it. */
  private Outcome started(ManifestRequest request, ManifestEvent event) {
    if (event.getPlanId() == null || !event.getPlanId().equals(request.planId())) return Outcome.ignored("PLAN_MISMATCH");
    if (request.status() != RequestStatus.PLAN_AUTHORIZED && request.status() != RequestStatus.RECOVERY_REQUIRED) return Outcome.ignored("OUT_OF_ORDER");
    if (!execution.acknowledged(event.getPlanId())) {
      log.warn("EXECUTION_STARTED for plan {} of request {} without a live authorization; ignored", event.getPlanId(), request.id());
      return Outcome.ignored("NO_AUTHORIZATION");
    }
    transition(request, RequestStatus.EXECUTING, "Execution started by the backend", event.getEventId(), null, null, null);
    requests.reasonCode(request.id(), null);
    requestPlans.mark(event.getPlanId(), RequestPlan.Status.EXECUTING, clock.instant());
    execution.recovered(request);
    return Outcome.ok("EXECUTING");
  }

  /**
   * The backend's answer to a status query sent during recovery. A confirmed outcome ends the request like the outcome
   * event would have; a running execution takes the request out of recovery; a plan the backend never executed, once
   * the command can no longer be accepted, ends the request without execution. An answer that settles nothing leaves
   * the request in recovery: the slot is kept and the query is repeated.
   */
  private Outcome planStatus(ManifestRequest request, ManifestEvent event) {
    com.itland.platform.avro.PlanStatusPayload p = (com.itland.platform.avro.PlanStatusPayload) event.getPayload();
    if (request.status() != RequestStatus.RECOVERY_REQUIRED || event.getPlanId() == null || !event.getPlanId().equals(request.planId())) {
      return Outcome.ignored("NOT_IN_RECOVERY");
    }
    audit.record("system", "EXECUTION_STATUS_REPORTED", "manifest_request", request.id(), request.id(),
        Map.of("planId", event.getPlanId(), "status", p.getStatus(), "eventId", event.getEventId()));
    return switch (p.getStatus()) {
      case "COMPLETED" -> terminal(request, event, RequestStatus.COMPLETED, "Recovered: the backend reports the plan completed");
      case "FAILED" -> terminal(request, event, RequestStatus.FAILED, "Recovered: the backend reports the plan failed");
      case "EXECUTING" -> {
        execution.acknowledged(event.getPlanId());
        transition(request, RequestStatus.EXECUTING, "Recovered: the backend is executing the plan", event.getEventId(), null, null, null);
        requests.reasonCode(request.id(), null);
        execution.recovered(request);
        yield Outcome.ok("EXECUTING");
      }
      case "PROPOSED", "DISCARDED", "EXPIRED" -> {
        // Never executed. The command's acceptance window is over (that is why the request is in recovery), so the
        // backend will refuse it should it still arrive: closing the request cannot be overtaken by an execution.
        if ("PROPOSED".equals(p.getStatus())) {
          publisher.enqueueReject(request, event.getPlanId(), request.planDigest(), null, "AUTHORIZATION_EXPIRED", List.of());
        }
        Outcome outcome = terminal(request, event, RequestStatus.REJECTED_BY_ORCHESTRATOR, "Recovered: the backend never executed the plan (" + p.getStatus() + ")");
        requests.reasonCode(request.id(), "EXECUTION_NOT_STARTED");
        yield outcome;
      }
      default -> Outcome.ok("STILL_UNKNOWN");
    };
  }

  /** An authorized plan refused as stale is replaced, as long as it is the request's current plan and attempts remain. */
  private boolean replannable(ManifestRequest request, ManifestEvent event) {
    return request.status() == RequestStatus.PLAN_AUTHORIZED && !request.dryRun()
        && event.getPlanId() != null && event.getPlanId().equals(request.planId())
        && requestPlans.findByRequest(request.id()).size() < maxPlanAttempts;
  }

  /**
   * The Orchestrator refused the authorized plan before dispatching anything because the confirmed state moved. The
   * attempt is closed as STALE, its quota reservation is released and the same manifest is submitted again; the new
   * plan goes through the whole stage 2 (policy decision, approval when required) like the first one.
   */
  private Outcome replan(ManifestRequest request, ManifestEvent event, String message) {
    Instant now = clock.instant();
    int next = requestPlans.findByRequest(request.id()).size() + 1;
    requestPlans.mark(event.getPlanId(), RequestPlan.Status.STALE, now);
    reservations.release(request.id(), "STALE_PLAN");
    // The request keeps the team slot: the replacement plan is requested under the same generation.
    execution.settle(event.getPlanId(), com.itland.governance.domain.execution.ExecutionAuthorization.Status.INVALIDATED);
    ManifestRequest waiting = transition(request, RequestStatus.SUBMITTED, "Plan " + event.getPlanId() + " is stale (" + message + "); requesting attempt " + next,
        event.getEventId(), null, null, event.getStateVersion());
    requests.reasonCode(request.id(), "PLAN_STALE_REPLANNING");
    String outboxId = publisher.enqueueSubmit(waiting);
    audit.record("system", "REQUEST_REPLANNED", "manifest_request", request.id(), request.id(),
        Map.of("eventId", event.getEventId(), "stalePlanId", event.getPlanId(), "attempt", next, "outboxId", outboxId));
    return Outcome.ok("REPLANNED");
  }

  /** Fail-closed fallback once retries are exhausted: make sure the Orchestrator drops the plan. */
  public void onExhausted(ManifestEvent event, String error) {
    requests.findById(event.getRequestId()).ifPresent(request -> {
      if (event.getPayload() instanceof PlanProposedPayload && !request.status().terminal()) {
        publisher.enqueueReject(request, event.getPlanId(), event.getPlanDigest(), null, "EVALUATION_ERROR", List.of());
        if (RequestLifecycle.canTransition(request.status(), RequestStatus.FAILED)) {
          // The plan was refused at the Orchestrator and nothing will evaluate it again: the request ends and the team is freed.
          transition(request, RequestStatus.FAILED, "Policy evaluation unavailable: " + error, event.getEventId(), null, null, null);
          requests.reasonCode(request.id(), "POLICY_EVALUATION_UNAVAILABLE");
          requestPlans.mark(event.getPlanId(), RequestPlan.Status.DISCARDED, clock.instant());
        }
        execution.release(request, "EVALUATION_EXHAUSTED");
        audit.record("system", "STAGE2_EVALUATION_EXHAUSTED", "manifest_request", request.id(), request.id(), Map.of("error", error == null ? "" : error));
      }
    });
  }

  /** Usage figures a stage 2 decision was computed on; compared again under the team lock before it is applied. */
  record UsageFingerprint(Object current, Object reserved, Object delta, Object repositoryStateVersion) {
    static UsageFingerprint of(UsageSnapshot u) {
      return new UsageFingerprint(u.current(), u.reserved(), u.delta(), u.repositoryStateVersion());
    }
  }

  /** Result of {@link #preparePlan}: either the event is finished, or a stored plan waits for its evaluation. */
  public record PlanStep(Outcome finished, ManifestRequest proposed, ProposedPlan plan, String eventId, UsageFingerprint usage, String approvalId) {
    public PlanStep(Outcome finished, ManifestRequest proposed, ProposedPlan plan, String eventId, UsageFingerprint usage) {
      this(finished, proposed, plan, eventId, usage, null);
    }

    public boolean needsEvaluation() {
      return finished == null;
    }

    /** The plan is evaluated again because the approval case that held it was approved. */
    public boolean afterApproval() {
      return approvalId != null;
    }
  }

  /**
   * Step 1 of the re-evaluation that follows an approved stage 2 case, in one transaction. The case binds one stored
   * plan by id and digest: only that plan, still the request's current one, can be evaluated with its evidence. When
   * the confirmed state moved past the plan, the plan is dropped at the Orchestrator and a new one is requested (the
   * new plan has another digest, so the approval does not carry over); once the plan attempts are used up the request
   * ends as STALE_PLAN.
   */
  public PlanStep prepareRevalidation(com.itland.governance.domain.approval.ApprovalCase approval, String actor) {
    ManifestRequest request = requests.findById(approval.requestId()).orElseThrow();
    if (request.status() != RequestStatus.PENDING_APPROVAL_STAGE2 || !approval.planId().equals(request.planId())) {
      log.info("Request {} is {} on plan {} after approval {}; nothing to release", request.id(), request.status(), request.planId(), approval.id());
      return finished(Outcome.ignored("REQUEST_MOVED"));
    }
    ProposedPlan plan = plans.findByPlanId(approval.planId()).orElseThrow(() -> new IllegalStateException("Approved plan no longer stored"));
    if (!plan.planDigest().equals(approval.planDigest())) {
      throw new IllegalStateException("Approval " + approval.id() + " does not refer to the request's current plan");
    }
    // The slot was given back for the human wait. Without it nothing of this team may be evaluated for execution:
    // the request queues behind the current owner and this step runs again when its turn comes.
    if (!execution.acquireForRevalidation(request, approval.id(), actor)) {
      return finished(Outcome.ok("WAITING_FOR_TEAM_SLOT"));
    }
    Optional<Long> latest = plans.latestStateVersion(request.teamId(), request.repositoryId(), request.environment());
    if (latest.isPresent() && latest.get() > plan.stateVersion()) {
      Instant now = clock.instant();
      String message = "Plan computed against state version " + plan.stateVersion() + " but repository is at " + latest.get();
      String rejectId = publisher.enqueueReject(request, plan.planId(), plan.planDigest(), approval.openingEvaluationId(), "STALE_PLAN", List.of());
      Map<String, Object> details = new java.util.LinkedHashMap<>();
      details.put("approvalId", approval.id());
      details.put("planId", plan.planId());
      details.put("result", "STALE");
      details.put("outboxId", rejectId);
      requestPlans.mark(plan.planId(), RequestPlan.Status.STALE, now);
      int attempts = requestPlans.findByRequest(request.id()).size();
      if (attempts < maxPlanAttempts) {
        ManifestRequest waiting = transition(request, RequestStatus.SUBMITTED, message + "; requesting attempt " + (attempts + 1), null, null, null, null);
        requests.reasonCode(request.id(), "PLAN_STALE_REPLANNING");
        details.put("attempt", attempts + 1);
        details.put("submitOutboxId", publisher.enqueueSubmit(waiting));
        audit.record(actor, "APPROVAL_RELEASE_STALE", "manifest_request", request.id(), request.id(), details);
        audit.record("system", "REQUEST_REPLANNED", "manifest_request", request.id(), request.id(),
            Map.of("stalePlanId", plan.planId(), "attempt", attempts + 1, "approvalId", approval.id()));
        return finished(Outcome.ok("REPLANNED"));
      }
      transition(request, RequestStatus.STALE_PLAN, message + "; resubmit to replan", null, null, null, null);
      execution.release(request, "STALE_PLAN");
      audit.record(actor, "APPROVAL_RELEASE_STALE", "manifest_request", request.id(), request.id(), details);
      return finished(Outcome.ok("STALE_PLAN"));
    }
    return new PlanStep(null, request, plan, null, fingerprint(request, plan), approval.id());
  }

  /** The re-evaluation after an approval could not be obtained within the retry budget: the plan is dropped, the request fails. */
  public void revalidationExhausted(com.itland.governance.domain.approval.ApprovalCase approval, String error) {
    ManifestRequest request = requests.findById(approval.requestId()).orElseThrow();
    if (request.status() != RequestStatus.PENDING_APPROVAL_STAGE2 || !approval.planId().equals(request.planId())) return;
    transition(request, RequestStatus.FAILED, "Policy evaluation unavailable after approval: " + error, null, null, null, null);
    requests.reasonCode(request.id(), "POLICY_EVALUATION_UNAVAILABLE");
    publisher.enqueueReject(request, approval.planId(), approval.planDigest(), null, "EVALUATION_ERROR", List.of());
    requestPlans.mark(approval.planId(), RequestPlan.Status.DISCARDED, clock.instant());
    execution.release(request, "REVALIDATION_EXHAUSTED");
    audit.record("system", "APPROVAL_REVALIDATION_EXHAUSTED", "manifest_request", request.id(), request.id(),
        Map.of("approvalId", approval.id(), "error", error == null ? "" : error));
  }

  /**
   * Step 1 of stage 2, in one transaction: validate the proposed plan against the request, store it with its evidence
   * and move the request to PLAN_PROPOSED. Running it again for the same event resumes where it stopped.
   */
  public PlanStep preparePlan(ManifestEvent event) {
    PlanProposedPayload payload = (PlanProposedPayload) event.getPayload();
    Optional<ManifestRequest> maybe = requests.findById(event.getRequestId());
    if (maybe.isEmpty()) {
      log.warn("Event {} refers to unknown request {}", event.getEventType(), event.getRequestId());
      // Safety net (e.g. legacy direct ingress): never leave an ungoverned plan pending in the Orchestrator.
      ManifestRequest ghost = new ManifestRequest(event.getRequestId(), "unknown", "", event.getTeamId(), event.getRepositoryId(), event.getEnvironment(),
          null, "", RequestStatus.RECEIVED, event.getPlanId(), event.getPlanDigest(), event.getStateVersion(), null, 0, clock.instant(), clock.instant(), null, RequestMode.APPLY, null, null, null);
      publisher.enqueueReject(ghost, event.getPlanId(), event.getPlanDigest(), null, "UNKNOWN_REQUEST", List.of());
      return finished(Outcome.ignored("UNKNOWN_REQUEST"));
    }
    ManifestRequest request = maybe.get();
    boolean samePlan = event.getPlanId().equals(request.planId());
    // The same event again (its work was interrupted or the evaluation failed): pick the stored plan up and evaluate.
    boolean resumed = samePlan && (request.status() == RequestStatus.PLAN_PROPOSED || request.status() == RequestStatus.EVALUATION_ERROR)
        && plans.findByPlanId(event.getPlanId()).map(p -> event.getEventId().equals(p.eventId())).orElse(false);
    if (resumed) {
      ProposedPlan stored = plans.findByPlanId(event.getPlanId()).orElseThrow();
      ManifestRequest proposed = request.status() == RequestStatus.PLAN_PROPOSED ? request
          : transition(request, RequestStatus.PLAN_PROPOSED, "Evaluating the plan again", event.getEventId(), null, null, null);
      return new PlanStep(null, proposed, stored, event.getEventId(), fingerprint(proposed, stored));
    }
    if (samePlan && (request.status() == RequestStatus.PLAN_PROPOSED || request.status() == RequestStatus.PENDING_APPROVAL_STAGE2 || request.status() == RequestStatus.PLAN_AUTHORIZED)) {
      return finished(Outcome.ignored("DUPLICATE_PLAN"));
    }
    if (!RequestLifecycle.canTransition(request.status(), RequestStatus.PLAN_PROPOSED)) {
      log.warn("PLAN_PROPOSED for request {} in state {} ignored (out of order)", request.id(), request.status());
      if (request.status().terminal()) {
        publisher.enqueueReject(request, event.getPlanId(), event.getPlanDigest(), null, "REQUEST_CLOSED", List.of());
      }
      return finished(Outcome.ignored("OUT_OF_ORDER"));
    }
    List<PlannedAction> actions = payload.getActions();
    // The canonicalization version says which digest the Orchestrator computed; version 2 covers operation, identity,
    // incarnation, dependencies and the state token as well.
    String expectedDigest = payload.getCanonicalizationVersion() >= Digests.CANONICALIZATION_V2
        ? Digests.planDigestV2(actions, payload.getManifestDigest(), payload.getStateToken())
        : Digests.planDigest(actions, payload.getManifestDigest(), event.getStateVersion() == null ? 0 : event.getStateVersion());
    if (!payload.getManifestDigest().equals(request.manifestDigest()) || !expectedDigest.equals(event.getPlanDigest())) {
      log.error("Plan {} for request {} fails integrity checks (manifest or plan digest mismatch)", event.getPlanId(), request.id());
      transition(request, RequestStatus.PLAN_REJECTED, "Plan integrity check failed", event.getEventId(), event.getPlanId(), event.getPlanDigest(), event.getStateVersion());
      requests.reasonCode(request.id(), "PLAN_INTEGRITY_FAILED");
      publisher.enqueueReject(request, event.getPlanId(), event.getPlanDigest(), null, "DIGEST_MISMATCH", List.of());
      execution.release(request, "PLAN_INTEGRITY_FAILED");
      return finished(Outcome.ok("INTEGRITY_REJECTED"));
    }
    ProposedPlan plan = new ProposedPlan(event.getPlanId(), request.id(), event.getPlanDigest(), payload.getManifestDigest(),
        event.getStateVersion() == null ? 0 : event.getStateVersion(),
        actions.stream().map(a -> new ProposedPlan.PlannedActionView(a.getActionId(), a.getResourceType(), a.getResourceName(), a.getActionType(), a.getPayload(),
            a.getOperation(), a.getResourceKey(), a.getIncarnationId(), a.getDependsOn())).toList(),
        event.getEventId(), clock.instant(), PlanFactsMapper.toMap(payload.getFacts(), json), payload.getStateToken());
    plans.upsert(plan);
    Instant now = clock.instant();
    if (requestPlans.findByExternalId(plan.planId()).isEmpty()) {
      // The plan exactly as received is kept as evidence, and recorded as the next attempt of the request.
      String artifactId = artifacts.insert(request.id(), RequestArtifact.Type.PLAN, ManifestEvent.class.getName(), event.getContractVersion(),
          payload.getCanonicalizationVersion(), plan.planDigest(), AvroJson.encode(event), now);
      Map<String, Object> token = new java.util.LinkedHashMap<>();
      token.put("stateVersion", plan.stateVersion());
      if (payload.getStateToken() != null) token.put("opaque", payload.getStateToken());
      RequestPlan attempt = requestPlans.recordAttempt(request.id(), plan.planId(), plan.planDigest(), plan.manifestDigest(), json.write(token),
          artifactId, event.getContractVersion(), payload.getValidUntil(), now);
      requests.pointToPlan(request.id(), attempt.id());
    }
    ManifestRequest proposed = transition(request, RequestStatus.PLAN_PROPOSED, "Plan proposed with " + actions.size() + " actions",
        event.getEventId(), plan.planId(), plan.planDigest(), plan.stateVersion());
    return new PlanStep(null, proposed, plan, event.getEventId(), fingerprint(proposed, plan));
  }

  /** Step 2 of stage 2, outside any transaction: the OPA evaluation of the stored plan. */
  public GovernanceDecision evaluatePlan(PlanStep step) {
    GovernanceDecision decision = evaluation.evaluate(GovernanceStage.ACTION_PLAN, step.proposed(), Set.of(), step.plan()).block(EVALUATION_TIMEOUT);
    if (decision == null) throw new RetryableException("Stage 2 evaluation produced no decision");
    return decision;
  }

  /**
   * Step 3 of stage 2, in one short transaction: under the team's row lock, check that the request and the usage the
   * decision was computed on are unchanged, then record the decision and its consequence (authorization with its quota
   * reservation, rejection, approval or dry-run report). A decision computed on figures that moved is thrown away and
   * the evaluation runs again.
   */
  public Outcome completePlan(PlanStep step, GovernanceDecision decision) {
    ManifestRequest proposed = requests.findById(step.proposed().id()).orElseThrow();
    ProposedPlan plan = step.plan();
    RequestStatus expected = step.afterApproval() ? RequestStatus.PENDING_APPROVAL_STAGE2 : RequestStatus.PLAN_PROPOSED;
    if (proposed.status() != expected || !plan.planId().equals(proposed.planId())) {
      // Cancelled, closed or replanned while the evaluation ran: the decision is evidence only.
      decisions.insert(decision);
      log.info("Request {} is {} after the evaluation of plan {}; decision {} recorded only", proposed.id(), proposed.status(), plan.planId(), decision.id());
      return Outcome.ignored("REQUEST_MOVED");
    }
    if (!proposed.dryRun()) {
      // Quota admission: the lock serialises the team's authorizations, the comparison makes sure the quota rule saw
      // every reservation committed before this one.
      reservations.lockTeam(proposed.teamId());
      if (decision.type() != DecisionType.ERROR && !fingerprint(proposed, plan).equals(step.usage())) {
        throw new RetryableException("Team usage or reservations changed during the evaluation of plan " + plan.planId());
      }
    }
    if (decision.type() == DecisionType.ERROR) {
      // A technical failure decides nothing: the request keeps waiting on this plan, qualified by a reason code, and
      // the caller evaluates again. Nothing else is recorded, as before when the whole attempt rolled back.
      requests.reasonCode(proposed.id(), "POLICY_EVALUATION_RETRY");
      return Outcome.ok("EVALUATION_ERROR");
    }
    // A grant that lifted a finding and was revoked, changed or expired since the evaluation invalidates the decision.
    java.util.Optional<String> stale = grantGuard.firstStale(decision, clock.instant());
    if (stale.isPresent()) {
      throw new RetryableException("Grant " + stale.get() + " changed during the evaluation of plan " + plan.planId());
    }
    // So does configuration the decision read (team profile, limits, parameters, approver settings, release) when it
    // changed since: the team row is locked here, so a writer either committed before and is seen, or waits.
    if (!proposed.dryRun() && decision.type() == DecisionType.ALLOW) {
      java.util.Optional<String> changed = evaluation.configurationChangedSince(decision, proposed);
      if (changed.isPresent()) {
        throw new RetryableException(changed.get() + " changed during the evaluation of plan " + plan.planId());
      }
    }
    requests.reasonCode(proposed.id(), null);
    decisions.insert(decision);
    audit.record("system", "STAGE2_DECISION", "manifest_request", proposed.id(), proposed.id(),
        Map.of("decisionId", decision.id(), "type", decision.type().name(), "planId", plan.planId(), "policyRevision", decision.policyRevision(),
            "shadowFindings", decision.shadowViolations().size() + decision.shadowApprovals().size()));
    if (step.afterApproval()) {
      audit.record("system", "APPROVAL_RELEASE_STAGE2", "manifest_request", proposed.id(), proposed.id(),
          Map.of("approvalId", step.approvalId(), "decisionId", decision.id(), "result", decision.type().name(), "planId", plan.planId()));
    }
    String eventId = step.eventId();
    if (proposed.dryRun()) {
      return completeDryRun(proposed, plan, decision, eventId);
    }
    switch (decision.type()) {
      case ALLOW -> {
        if (execution.authorize(proposed, plan, decision).isEmpty()) {
          // The backend would refuse the plan (its validity passed while it was evaluated or approved): no authorization
          // is issued and a new plan is requested, under the slot the request already holds.
          return replanExpired(proposed, plan, decision);
        }
        transition(proposed, RequestStatus.PLAN_AUTHORIZED, step.afterApproval() ? "Approved; plan authorized" : "Stage 2 allowed", eventId, null, null, null);
        requestPlans.mark(plan.planId(), RequestPlan.Status.DISPATCHED, clock.instant());
        reservations.reserve(proposed, plan, decision.id());
        return Outcome.ok("AUTHORIZED");
      }
      case DENY -> {
        transition(proposed, RequestStatus.PLAN_REJECTED, (step.afterApproval() ? "Denied on re-evaluation after approval: " : "Denied by policy: ") + decision.blockingViolations().stream().map(v -> v.policyId()).distinct().toList(), eventId, null, null, null);
        publisher.enqueueReject(proposed, plan.planId(), plan.planDigest(), decision.id(), "POLICY_DENIED", decision.blockingViolations());
        requestPlans.mark(plan.planId(), RequestPlan.Status.DISCARDED, clock.instant());
        execution.release(proposed, "PLAN_REJECTED");
        return Outcome.ok("REJECTED");
      }
      case REQUIRE_APPROVAL -> {
        if (step.afterApproval()) {
          // Still outstanding with the evidence in hand: one more round, on the same plan, for what is missing.
          requests.reasonCode(proposed.id(), "APPROVAL_REQUIRED_AGAIN");
        } else {
          transition(proposed, RequestStatus.PENDING_APPROVAL_STAGE2, "Approval required: " + decision.enforcedApprovals().stream().map(a -> a.policyId()).distinct().toList(), eventId, null, null, null);
        }
        approvals.open(proposed, decision, GovernanceStage.ACTION_PLAN, plan);
        // Humans may take days: the team is not blocked meanwhile. The slot is taken again after the approval.
        execution.release(proposed, "PENDING_APPROVAL");
        return Outcome.ok("PENDING_APPROVAL");
      }
      default -> throw new IllegalStateException("Unexpected decision type " + decision.type());
    }
  }

  private Outcome replanExpired(ManifestRequest proposed, ProposedPlan plan, GovernanceDecision decision) {
    Instant now = clock.instant();
    requestPlans.mark(plan.planId(), RequestPlan.Status.EXPIRED, now);
    publisher.enqueueReject(proposed, plan.planId(), plan.planDigest(), decision.id(), "PLAN_EXPIRED", List.of());
    int attempts = requestPlans.findByRequest(proposed.id()).size();
    if (attempts >= maxPlanAttempts) {
      transition(proposed, RequestStatus.STALE_PLAN, "Plan " + plan.planId() + " expired before it could be authorized; resubmit to replan", null, null, null, null);
      execution.release(proposed, "STALE_PLAN");
      return Outcome.ok("STALE_PLAN");
    }
    ManifestRequest waiting = transition(proposed, RequestStatus.SUBMITTED, "Plan " + plan.planId() + " expired before it could be authorized; requesting attempt "
        + (attempts + 1), null, null, null, null);
    requests.reasonCode(proposed.id(), "PLAN_STALE_REPLANNING");
    String outboxId = publisher.enqueueSubmit(waiting);
    audit.record("system", "REQUEST_REPLANNED", "manifest_request", proposed.id(), proposed.id(),
        Map.of("stalePlanId", plan.planId(), "attempt", attempts + 1, "outboxId", outboxId, "reason", "PLAN_EXPIRED"));
    return Outcome.ok("REPLANNED");
  }

  private UsageFingerprint fingerprint(ManifestRequest request, ProposedPlan plan) {
    return UsageFingerprint.of(usageProjector.project(request, GovernanceStage.ACTION_PLAN, plan, clock.instant()));
  }

  private static PlanStep finished(Outcome outcome) {
    return new PlanStep(outcome, null, null, null, null);
  }

  /**
   * A dry run ends with its report: no approval task, no authorization, no reservation. The plan is discarded at the
   * Orchestrator either way. A denial is a rejection like any other; everything else is a completed dry run that
   * carries the policy outcome.
   */
  private Outcome completeDryRun(ManifestRequest proposed, ProposedPlan plan, GovernanceDecision decision, String eventId) {
    boolean denied = decision.type() == DecisionType.DENY;
    String reason = switch (decision.type()) {
      case DENY -> "Dry run: denied by policy: " + decision.blockingViolations().stream().map(v -> v.policyId()).distinct().toList();
      case REQUIRE_APPROVAL -> "Dry run: approval would be required: " + decision.enforcedApprovals().stream().map(a -> a.policyId()).distinct().toList();
      default -> "Dry run: the plan would be authorized";
    };
    transition(proposed, denied ? RequestStatus.PLAN_REJECTED : RequestStatus.DRY_RUN_COMPLETED, reason, eventId, null, null, null);
    requests.reasonCode(proposed.id(), switch (decision.type()) {
      case DENY -> "POLICY_DENIED_PLAN";
      case REQUIRE_APPROVAL -> "PLAN_APPROVAL_REQUIRED";
      default -> "PLAN_WOULD_BE_AUTHORIZED";
    });
    publisher.enqueueReject(proposed, plan.planId(), plan.planDigest(), decision.id(), "DRY_RUN", denied ? decision.blockingViolations() : List.of());
    requestPlans.mark(plan.planId(), RequestPlan.Status.DISCARDED, clock.instant());
    return Outcome.ok(denied ? "DRY_RUN_REJECTED" : "DRY_RUN_COMPLETED");
  }

  private Outcome terminal(ManifestRequest request, ManifestEvent event, RequestStatus target, String reason) {
    if (!RequestLifecycle.canTransition(request.status(), target)) {
      log.warn("{} for request {} in state {} ignored (out of order)", event.getEventType(), request.id(), request.status());
      return Outcome.ignored("OUT_OF_ORDER");
    }
    if (request.planId() != null && event.getPlanId() != null && !request.planId().equals(event.getPlanId())) {
      log.warn("{} for request {} refers to plan {} but current plan is {}; ignored", event.getEventType(), request.id(), event.getPlanId(), request.planId());
      return Outcome.ignored("PLAN_MISMATCH");
    }
    transition(request, target, reason, event.getEventId(), null, null, event.getStateVersion());
    Instant now = clock.instant();
    RequestPlan.Status planStatus = switch (target) {
      case COMPLETED -> RequestPlan.Status.SUCCEEDED;
      case FAILED -> RequestPlan.Status.PARTIALLY_FAILED;
      case STALE_PLAN -> RequestPlan.Status.STALE;
      default -> RequestPlan.Status.DISCARDED;
    };
    requestPlans.mark(event.getPlanId() == null ? request.planId() : event.getPlanId(), planStatus, now);
    if (target == RequestStatus.COMPLETED || target == RequestStatus.FAILED) {
      // What the backend confirmed, per action, exactly as reported.
      String resultArtifactId = artifacts.insert(request.id(), RequestArtifact.Type.EXECUTION_RESULT, ManifestEvent.class.getName(), event.getContractVersion(), 1,
          Digests.sha256(AvroJson.encode(event)), AvroJson.encode(event), now);
      // Exemptions are tightened or ended from this evidence, per action, as work of its own: a partial failure
      // changes only what its successful actions confirm.
      String executedPlan = event.getPlanId() == null ? request.planId() : event.getPlanId();
      if (executedPlan != null) {
        work.enqueue(com.itland.governance.application.exceptions.ResourceExemptionLifecycleService.workKey(resultArtifactId), request.id(),
            com.itland.governance.domain.request.WorkItem.Type.RECONCILE_EXEMPTIONS,
            Map.of("executionResultArtifactId", resultArtifactId, "planId", executedPlan), now);
      }
    }
    approvals.cancel(request.id(), "Request ended: " + target);
    reservations.release(request.id(), target.name());
    execution.settle(event.getPlanId() == null ? request.planId() : event.getPlanId(), target == RequestStatus.COMPLETED || target == RequestStatus.FAILED
        ? com.itland.governance.domain.execution.ExecutionAuthorization.Status.COMPLETED
        : com.itland.governance.domain.execution.ExecutionAuthorization.Status.INVALIDATED);
    // A confirmed outcome (or a plan the backend confirms it never executed) frees the team for its next request.
    execution.release(request, target.name());
    if (target == RequestStatus.COMPLETED || target == RequestStatus.FAILED) {
      // The confirmed state (teams.repo.manifest) carries topic names only; remember the partitions this manifest declared.
      usage.recordDeclaredPartitions(request.teamId(), request.repositoryId(), request.environment(), UsageMath.declaredPartitions(request.manifest()), clock.instant());
    }
    audit.record("system", "REQUEST_" + target.name(), "manifest_request", request.id(), request.id(), Map.of("eventId", event.getEventId(), "reason", reason));
    return Outcome.ok(target.name());
  }

  private ManifestRequest transition(ManifestRequest request, RequestStatus to, String reason, String eventId, String planId, String planDigest, Long stateVersion) {
    ManifestRequest fresh = requests.findById(request.id()).orElseThrow();
    if (!RequestLifecycle.canTransition(fresh.status(), to)) {
      throw new IllegalStateException("Request " + request.id() + " is " + fresh.status() + "; cannot move to " + to);
    }
    if (!requests.transition(fresh.id(), fresh.version(), fresh.status(), to, reason, eventId, planId, planDigest, stateVersion, clock.instant())) {
      throw new RetryableException("Concurrent modification of request " + request.id());
    }
    log.info("Request {} {} -> {} ({})", request.id(), fresh.status(), to, reason);
    return requests.findById(request.id()).orElseThrow();
  }
}
