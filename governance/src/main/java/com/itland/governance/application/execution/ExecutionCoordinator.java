package com.itland.governance.application.execution;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.lifecycle.ManifestEventHandler.RetryableException;
import com.itland.governance.configuration.GovernanceProperties;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.execution.ExecutionAuthorization;
import com.itland.governance.domain.execution.ExecutionAuthorization.Status;
import com.itland.governance.domain.execution.TeamExecutionSlot;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.domain.request.RequestPlan;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.kafka.ManifestCommandPublisher;
import com.itland.governance.infrastructure.persistence.ExecutionAuthorizationRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.RequestPlanRepository;
import com.itland.governance.infrastructure.persistence.TeamExecutionSlotRepository;
import com.itland.governance.infrastructure.persistence.WorkItemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Execution consistency (data model 10.6, 11.1, 15.3). Two records, both written in the caller's transaction:
 *
 * <ul>
 *   <li>the <b>team slot</b>: one apply request of a team at a time, from the moment its plan is requested until the
 *       backend confirms a terminal outcome. A request that finds the slot taken is queued and resumed, in arrival
 *       order, when the slot is released. The slot is given back while a request waits for a human approval and taken
 *       again for the evaluation that follows the approval. It is never released on a timeout: an execution whose
 *       outcome is unknown keeps it, in recovery;</li>
 *   <li>the <b>execution authorization</b>: the one permission to execute one exact plan, with the generation of the
 *       slot (fencing token) and the window in which the backend may accept the command. At most one is live per plan.</li>
 * </ul>
 */
@Service
public class ExecutionCoordinator {

  private static final Logger log = LoggerFactory.getLogger(ExecutionCoordinator.class);
  public static final String WAITING_FOR_SLOT = "WAITING_FOR_TEAM_SLOT";

  private final TeamExecutionSlotRepository slots;
  private final ExecutionAuthorizationRepository authorizations;
  private final ManifestRequestRepository requests;
  private final RequestPlanRepository requestPlans;
  private final WorkItemRepository work;
  private final ManifestCommandPublisher publisher;
  private final AuditService audit;
  private final GovernanceProperties.Workflow workflow;
  private final Clock clock;

  public ExecutionCoordinator(TeamExecutionSlotRepository slots, ExecutionAuthorizationRepository authorizations, ManifestRequestRepository requests,
                              RequestPlanRepository requestPlans, WorkItemRepository work, ManifestCommandPublisher publisher, AuditService audit,
                              GovernanceProperties properties, Clock clock) {
    this.slots = slots;
    this.authorizations = authorizations;
    this.requests = requests;
    this.requestPlans = requestPlans;
    this.work = work;
    this.publisher = publisher;
    this.audit = audit;
    this.workflow = properties.workflow();
    this.clock = clock;
  }

  // ---- planning ----

  /**
   * Asks the Orchestrator for a plan (the request is already SUBMITTED). An apply request needs the team slot first:
   * when another request of the team holds it, this one is queued and the planning command is sent when its turn
   * comes. A dry run plans read-only and needs no slot. Returns the outbox id, or null when the request was queued.
   */
  public String requestPlan(ManifestRequest request) {
    if (request.dryRun()) return publisher.enqueueSubmit(request);
    Instant now = clock.instant();
    TeamExecutionSlot slot = slots.lock(request.teamId(), now);
    if (slot.state() == TeamExecutionSlot.State.IDLE) {
      long token = slots.acquire(request.teamId(), request.id(), null, now);
      log.info("Team slot of {} acquired by request {} (generation {})", request.teamId(), request.id(), token);
    } else if (!slot.ownedBy(request.id())) {
      slots.enqueueWaiter(request.id(), request.teamId(), TeamExecutionSlot.Purpose.PLAN, Map.of(), now);
      requests.reasonCode(request.id(), WAITING_FOR_SLOT);
      log.info("Request {} waits for the team slot of {} (held by {})", request.id(), request.teamId(), slot.ownerRequestId());
      audit.record("system", "TEAM_SLOT_WAITING", "manifest_request", request.id(), request.id(),
          Map.of("teamId", request.teamId(), "heldBy", slot.ownerRequestId(), "purpose", "PLAN"));
      return null;
    }
    return publisher.enqueueSubmit(request);
  }

  /**
   * The slot for the evaluation that follows an approval (it was given back while the humans decided). False when
   * another request holds it: this one is queued and its re-evaluation is scheduled again when its turn comes.
   */
  public boolean acquireForRevalidation(ManifestRequest request, String approvalCaseId, String actor) {
    Instant now = clock.instant();
    TeamExecutionSlot slot = slots.lock(request.teamId(), now);
    if (slot.ownedBy(request.id())) return true;
    if (slot.state() == TeamExecutionSlot.State.IDLE) {
      slots.acquire(request.teamId(), request.id(), request.planId(), now);
      return true;
    }
    Map<String, Object> subject = new LinkedHashMap<>();
    subject.put("approvalCaseId", approvalCaseId);
    subject.put("actor", actor == null ? "system" : actor);
    slots.enqueueWaiter(request.id(), request.teamId(), TeamExecutionSlot.Purpose.REVALIDATE, subject, now);
    requests.reasonCode(request.id(), WAITING_FOR_SLOT);
    audit.record("system", "TEAM_SLOT_WAITING", "manifest_request", request.id(), request.id(),
        Map.of("teamId", request.teamId(), "heldBy", slot.ownerRequestId(), "purpose", "REVALIDATE"));
    return false;
  }

  // ---- authorization ----

  /**
   * Issues the authorization of an allowed plan and stores its execution command, under the slot row lock. Returns
   * empty when the plan can no longer be accepted by the backend (its validity passed): nothing is issued and the
   * caller asks for a new plan.
   */
  public Optional<ExecutionAuthorization> authorize(ManifestRequest request, ProposedPlan plan, GovernanceDecision decision) {
    Instant now = clock.instant();
    TeamExecutionSlot slot = slots.lock(request.teamId(), now);
    long token;
    if (slot.ownedBy(request.id())) {
      token = slot.fencingToken();
    } else if (slot.state() == TeamExecutionSlot.State.IDLE) {
      token = slots.acquire(request.teamId(), request.id(), plan.planId(), now);
    } else {
      throw new RetryableException("Team slot of " + request.teamId() + " is held by request " + slot.ownerRequestId());
    }
    Instant expires = now.plus(workflow.authorizationValidity());
    Instant validUntil = requestPlans.findByExternalId(plan.planId()).map(RequestPlan::validUntil).orElse(null);
    if (validUntil != null && validUntil.isBefore(expires)) expires = validUntil;
    if (!expires.isAfter(now)) return Optional.empty();

    slots.bindPlan(request.teamId(), plan.planId(), now);
    String id = "exa-" + UUID.randomUUID();
    ManifestCommandPublisher.Sent sent = publisher.enqueueAuthorize(request, plan, decision.id(), id, token, expires);
    Map<String, Object> stateToken = new LinkedHashMap<>();
    stateToken.put("stateVersion", plan.stateVersion());
    if (plan.stateToken() != null) stateToken.put("opaque", plan.stateToken());
    List<String> cases = decision.evidence() == null ? List.of() : decision.evidence().approvalEvidenceRefs();
    ExecutionAuthorization authorization = new ExecutionAuthorization(id, request.id(), plan.planId(), decision.id(), plan.planDigest(), stateToken, cases,
        request.teamId(), token, now, expires, Status.ISSUED, sent.commandId(), sent.outboxId(), null, now, 0);
    authorizations.insert(authorization);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("authorizationId", id);
    details.put("planId", plan.planId());
    details.put("decisionId", decision.id());
    details.put("commandId", sent.commandId());
    details.put("outboxId", sent.outboxId());
    details.put("teamFencingToken", token);
    details.put("expiresAt", expires.toString());
    details.put("approvalCaseIds", cases);
    audit.record("system", "EXECUTION_AUTHORIZED", "execution_authorization", id, request.id(), details);
    return Optional.of(authorization);
  }

  /** The backend confirmed that it started executing the command. */
  public boolean acknowledged(String planId) {
    Instant now = clock.instant();
    return authorizations.lockLiveByPlan(planId)
        .map(a -> authorizations.transition(a.id(), List.of(Status.ISSUED, Status.PUBLISHED, Status.OUTCOME_UNKNOWN), Status.ACKNOWLEDGED, now))
        .orElse(false);
  }

  /** Closes the live authorization of a plan: COMPLETED on a confirmed outcome, INVALIDATED or EXPIRED when it was never executed. */
  public void settle(String planId, Status outcome) {
    if (planId == null) return;
    Instant now = clock.instant();
    authorizations.lockLiveByPlan(planId).ifPresent(a ->
        authorizations.transition(a.id(), List.of(Status.ISSUED, Status.PUBLISHED, Status.ACKNOWLEDGED, Status.OUTCOME_UNKNOWN), outcome, now));
  }

  // ---- release and hand-over ----

  /**
   * The request no longer needs the slot (terminal outcome, denial, waiting for an approval, cancellation). The slot
   * is handed to the oldest request of the team that waits for it, whose next step is started here.
   */
  public void release(ManifestRequest request, String reason) {
    Instant now = clock.instant();
    slots.removeWaiter(request.id());
    TeamExecutionSlot slot = slots.lock(request.teamId(), now);
    if (!slot.ownedBy(request.id())) return;
    slots.release(request.teamId(), now);
    log.info("Team slot of {} released by request {} ({})", request.teamId(), request.id(), reason);
    handOver(request.teamId(), now);
  }

  /** Gives an idle slot to the oldest request waiting for it. Does nothing while the slot has an owner. */
  public void handOverIfIdle(String teamId) {
    Instant now = clock.instant();
    if (slots.lock(teamId, now).state() == TeamExecutionSlot.State.IDLE) handOver(teamId, now);
  }

  private void handOver(String teamId, Instant now) {
    Optional<TeamExecutionSlot.Waiter> next;
    while ((next = slots.nextWaiter(teamId)).isPresent()) {
      TeamExecutionSlot.Waiter waiter = next.get();
      slots.removeWaiter(waiter.requestId());
      ManifestRequest waiting = requests.findById(waiter.requestId()).orElse(null);
      if (waiting == null) continue;
      if (waiter.purpose() == TeamExecutionSlot.Purpose.PLAN && waiting.status() == RequestStatus.SUBMITTED) {
        long token = slots.acquire(teamId, waiting.id(), null, now);
        requests.reasonCode(waiting.id(), null);
        String outboxId = publisher.enqueueSubmit(waiting);
        audit.record("system", "TEAM_SLOT_GRANTED", "manifest_request", waiting.id(), waiting.id(),
            Map.of("teamId", teamId, "purpose", "PLAN", "teamFencingToken", token, "outboxId", outboxId));
        return;
      }
      if (waiter.purpose() == TeamExecutionSlot.Purpose.REVALIDATE && waiting.status() == RequestStatus.PENDING_APPROVAL_STAGE2) {
        long token = slots.acquire(teamId, waiting.id(), waiting.planId(), now);
        requests.reasonCode(waiting.id(), null);
        String approvalCaseId = String.valueOf(waiter.subject().get("approvalCaseId"));
        work.enqueue("REVALIDATE_APPROVAL:" + approvalCaseId + ":slot:" + token, waiting.id(), WorkItem.Type.REVALIDATE_APPROVAL, waiter.subject(), now);
        audit.record("system", "TEAM_SLOT_GRANTED", "manifest_request", waiting.id(), waiting.id(),
            Map.of("teamId", teamId, "purpose", "REVALIDATE", "teamFencingToken", token));
        return;
      }
      log.info("Request {} no longer waits for the team slot of {} (status {}); skipped", waiting.id(), teamId, waiting.status());
    }
  }

  // ---- recovery ----

  /** The outcome of a dispatched command is not known: the request and the slot go into recovery; the slot is kept. */
  public void outcomeUnknown(ExecutionAuthorization authorization, String why) {
    Instant now = clock.instant();
    if (!authorizations.transition(authorization.id(), List.of(Status.ISSUED, Status.PUBLISHED, Status.ACKNOWLEDGED), Status.OUTCOME_UNKNOWN, now)) return;
    ManifestRequest request = requests.findById(authorization.requestId()).orElseThrow();
    TeamExecutionSlot slot = slots.lock(authorization.teamId(), now);
    if (slot.ownedBy(request.id())) slots.state(authorization.teamId(), TeamExecutionSlot.State.RECOVERY_REQUIRED, now);
    if (request.status() == RequestStatus.PLAN_AUTHORIZED || request.status() == RequestStatus.EXECUTING) {
      requests.transition(request.id(), request.version(), request.status(), RequestStatus.RECOVERY_REQUIRED, why, null, null, null, null, now);
      requests.reasonCode(request.id(), "EXECUTION_OUTCOME_UNKNOWN");
    }
    audit.record("system", "EXECUTION_OUTCOME_UNKNOWN", "execution_authorization", authorization.id(), request.id(),
        Map.of("planId", authorization.planId(), "commandId", authorization.commandId(), "reason", why));
    log.warn("Outcome of execution command {} for request {} is unknown ({}); team slot of {} kept in recovery", authorization.commandId(),
        request.id(), why, authorization.teamId());
    queryStatus(authorization, request);
  }

  /** Asks the backend what became of the plan and its execution command. Never sends the command again. */
  public void queryStatus(ExecutionAuthorization authorization, ManifestRequest request) {
    publisher.enqueuePlanStatus(request, authorization.planId(), authorization.planDigest(), authorization.commandId());
    authorizations.statusQueried(authorization.id(), clock.instant());
  }

  /** Execution resumed or was found running: the slot is held normally again. */
  public void recovered(ManifestRequest request) {
    Instant now = clock.instant();
    TeamExecutionSlot slot = slots.lock(request.teamId(), now);
    if (slot.ownedBy(request.id()) && slot.state() == TeamExecutionSlot.State.RECOVERY_REQUIRED) {
      slots.state(request.teamId(), TeamExecutionSlot.State.HELD, now);
    }
  }

  public Optional<TeamExecutionSlot> slot(String teamId) {
    return slots.find(teamId);
  }
}
