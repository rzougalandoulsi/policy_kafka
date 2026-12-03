package com.itland.governance.application.approvals.workflow;

import tools.jackson.core.type.TypeReference;
import com.itland.governance.application.approvals.ApprovalEvidenceService;
import com.itland.governance.application.approvals.ApprovalExceptions.ApprovalRuleException;
import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.policy.NotFoundException;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.configuration.Json;
import com.itland.governance.domain.approval.ApprovalAction;
import com.itland.governance.domain.approval.ApprovalCase;
import com.itland.governance.domain.approval.ApprovalStatus;
import com.itland.governance.domain.approval.ApprovalVerdict;
import com.itland.governance.domain.approval.ApprovalVotes;
import com.itland.governance.domain.decision.EvaluationEvidence;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.infrastructure.observability.Mdc;
import com.itland.governance.infrastructure.persistence.ApprovalRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.security.AccessDeniedException;
import com.itland.governance.infrastructure.security.CallerContext;
import com.itland.governance.infrastructure.security.TeamAuthorization;
import com.itland.platform.contracts.Digests;
import org.flowable.common.engine.api.FlowableException;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.engine.runtime.Execution;
import org.flowable.engine.runtime.ProcessInstance;
import org.flowable.task.api.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Human approvals on the embedded workflow engine (ADR 0011, ADR 0012). A case is opened for the requirements a final
 * evaluation left outstanding, on the exact content it evaluated. The engine owns the task, the deadline timer and the
 * cancellation; Governance checks every vote itself (eligible group, separation of duties, target, case state) under
 * the case row lock, records it as evidence, and only then completes the task. Assignment in the engine is never an
 * authorization.
 *
 * <p>A vote is recorded per requirement: one call votes on every requirement of the case the caller may decide, or on
 * the one it names. The case is approved when each requirement has its quorum of distinct principals; one rejection
 * ends it. Approval releases nothing here: see {@link ApprovalOutcomes#approved}.
 */
@Service
public class ApprovalWorkflowService {

  private static final Logger log = LoggerFactory.getLogger(ApprovalWorkflowService.class);
  private static final TypeReference<List<ApprovalCase.Requirement>> REQUIREMENTS = new TypeReference<>() {};
  private static final String IMPLICIT_KEY = "implicit:";

  public record Detail(ApprovalCase approval, List<ApprovalAction> actions, ManifestRequest request) {}

  /** One decision as the API received it. {@code requirementId} and {@code expectedTargetDigest} are optional. */
  public record Decision(ApprovalVerdict verdict, String requirementId, String expectedTargetDigest, String comment, String idempotencyKey) {}

  private final ApprovalRepository approvals;
  private final ManifestRequestRepository requests;
  private final ApprovalOutcomes outcomes;
  private final ApprovalEvidenceService evidence;
  private final TeamAuthorization authorization;
  private final AuditService audit;
  private final RuntimeService runtime;
  private final TaskService tasks;
  private final Blocking blocking;
  private final Json json;
  private final Clock clock;

  public ApprovalWorkflowService(ApprovalRepository approvals, ManifestRequestRepository requests, ApprovalOutcomes outcomes,
                                 ApprovalEvidenceService evidence, TeamAuthorization authorization, AuditService audit, RuntimeService runtime,
                                 TaskService tasks, Blocking blocking, Json json, Clock clock) {
    this.approvals = approvals;
    this.requests = requests;
    this.outcomes = outcomes;
    this.evidence = evidence;
    this.authorization = authorization;
    this.audit = audit;
    this.runtime = runtime;
    this.tasks = tasks;
    this.blocking = blocking;
    this.json = json;
    this.clock = clock;
  }

  // ---- opening ----

  /**
   * Opens the next approval round for the requirements the decision left outstanding and starts its process, in the
   * caller's transaction. Idempotent: a replayed trigger for the same target and requirements returns the open case.
   * An open case on another target (a replaced plan) is superseded first.
   */
  public ApprovalCase open(ManifestRequest request, GovernanceDecision decision, GovernanceStage stage, ProposedPlan plan) {
    EvaluationEvidence evaluated = decision.evidence();
    List<ApprovalCase.Requirement> requirements = evaluated == null || evaluated.requirementsJson() == null
        ? List.of() : json.read(evaluated.requirementsJson(), REQUIREMENTS);
    if (requirements.isEmpty()) {
      throw new IllegalStateException("Decision " + decision.id() + " requires approval but carries no approval requirement");
    }
    String requirementsDigest = evaluated.requirementsDigest() != null ? evaluated.requirementsDigest() : Digests.sha256(evaluated.requirementsJson());
    String targetDigest = stage == GovernanceStage.REQUEST ? request.manifestDigest() : plan.planDigest();

    Optional<ApprovalCase> open = openCase(request.id(), stage);
    if (open.isPresent()) {
      ApprovalCase existing = open.get();
      if (existing.targetDigest().equals(targetDigest) && existing.requirementsDigest().equals(requirementsDigest)) {
        log.info("Approval {} already open for request {} stage {}; not opening a second one", existing.id(), request.id(), stage);
        return existing;
      }
      cancelOne(existing, "Replaced by a new approval round", ApprovalStatus.SUPERSEDED);
    }
    Instant now = clock.instant();
    int shortest = requirements.stream().mapToInt(ApprovalCase.Requirement::expiresAfterSeconds).min().orElseThrow();
    String id = "apr-" + UUID.randomUUID();
    ApprovalCase approval = new ApprovalCase(id, request.id(), stage, plan == null ? null : plan.planId(), decision.id(),
        approvals.nextRound(request.id(), stage), targetDigest, request.manifestDigest(), plan == null ? null : plan.planDigest(), requirements,
        requirementsDigest, decision.policyRevision(), Digests.sha256(json.write(evaluated.configurationRevisions())), null, null, null, id,
        ApprovalStatus.PENDING, request.principalId(), now.plusSeconds(Math.max(1, shortest)), now, null, null, null, null, 0);
    try {
      approvals.insert(approval);
    } catch (DuplicateKeyException race) {
      return openCase(request.id(), stage).orElseThrow(() -> race);
    }
    approval = start(approval, request);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("stage", approval.stageName());
    details.put("round", approval.roundNumber());
    details.put("decisionId", decision.id());
    details.put("targetDigest", targetDigest);
    details.put("requirements", requirements.stream().map(ApprovalCase.Requirement::requirementId).toList());
    details.put("requirementsDigest", requirementsDigest);
    details.put("deadlineAt", approval.deadlineAt().toString());
    details.put("processInstanceId", approval.processInstanceId());
    audit.record("system", "APPROVAL_OPENED", "approval_case", approval.id(), request.id(), details);
    return approval;
  }

  private ApprovalCase start(ApprovalCase approval, ManifestRequest request) {
    ProcessInstance instance = runtime.createProcessInstanceBuilder()
        .processDefinitionKey(ApprovalProcess.definitionKey(approval.stage()))
        .businessKey(approval.businessKey())
        .name("Approval " + approval.id() + " of request " + request.id())
        .variables(ApprovalProcess.startVariables(approval, request))
        .start();
    approvals.bindProcess(approval.id(), instance.getId(), instance.getProcessDefinitionId(), instance.getProcessDefinitionVersion());
    log.info("Started {} process {} for approval {} (round {})", ApprovalProcess.definitionKey(approval.stage()), instance.getId(), approval.id(),
        approval.roundNumber());
    return approvals.findById(approval.id()).orElseThrow();
  }

  /**
   * Pending cases without a process instance were opened by the implementation that preceded the workflow engine.
   * Each one gets a process (and with it a deadline timer) so that nothing stays outside the engine.
   */
  public int adoptCasesWithoutProcess() {
    int adopted = 0;
    for (ApprovalCase orphan : blocking.transactional(() -> approvals.findPendingWithoutProcess(200))) {
      Boolean started = blocking.transactional(() -> {
        ApprovalCase locked = approvals.lockById(orphan.id()).orElseThrow();
        if (locked.status() != ApprovalStatus.PENDING || locked.processInstanceId() != null) return false;
        ManifestRequest request = requests.findById(locked.requestId()).orElseThrow();
        ApprovalCase bound = start(locked, request);
        audit.record("system", "APPROVAL_ADOPTED", "approval_case", bound.id(), request.id(), Map.of("processInstanceId", bound.processInstanceId()));
        return true;
      });
      if (Boolean.TRUE.equals(started)) adopted++;
    }
    return adopted;
  }

  private Optional<ApprovalCase> openCase(String requestId, GovernanceStage stage) {
    return approvals.findPendingByRequest(requestId).stream().filter(a -> a.stage() == stage).findFirst();
  }

  // ---- reading ----

  /** A listed case with its votes, so the list shows the tally of each requirement. */
  public record Listed(ApprovalCase approval, List<ApprovalAction> actions) {}

  public Mono<List<Listed>> list(CallerContext caller, ApprovalStatus status, String teamId, int limit) {
    return blocking.call(() -> {
      boolean privileged = authorization.isApprover(caller) || authorization.isAuditor(caller);
      if (!privileged && (teamId == null || !caller.memberOf(teamId))) {
        throw new AccessDeniedException("Specify one of your teams with ?teamId= to list its approvals");
      }
      List<ApprovalCase> cases = approvals.list(status, teamId, Math.min(Math.max(limit, 1), 500));
      Map<String, List<ApprovalAction>> votes = approvals.actionsByCase(cases.stream().map(ApprovalCase::id).toList());
      return cases.stream().map(c -> new Listed(c, votes.getOrDefault(c.id(), List.of()))).toList();
    });
  }

  public Mono<Detail> get(CallerContext caller, String approvalId) {
    return blocking.call(() -> {
      ApprovalCase approval = approvals.findById(approvalId).orElseThrow(() -> new NotFoundException("Approval " + approvalId + " not found"));
      ManifestRequest request = requests.findById(approval.requestId()).orElseThrow();
      // Whoever may vote on a requirement of the case may read what they are asked to approve.
      boolean mayDecide = approval.requirements().stream().anyMatch(r -> !ApprovalVotes.matchingGroups(r, caller.roles()).isEmpty());
      if (!mayDecide) authorization.requireView(caller, request.principalId(), request.teamId());
      return new Detail(approval, approvals.actions(approvalId), request);
    });
  }

  // ---- deciding ----

  public Mono<Detail> decide(CallerContext approver, String approvalId, Decision decision) {
    return blocking.inTransaction(() -> decideNow(approver, approvalId, decision));
  }

  Detail decideNow(CallerContext approver, String approvalId, Decision decision) {
    ApprovalCase approval = approvals.lockById(approvalId).orElseThrow(() -> new NotFoundException("Approval " + approvalId + " not found"));
    ManifestRequest request = requests.findById(approval.requestId()).orElseThrow();
    try (Mdc ignored = Mdc.of(request.id(), approval.planId(), approvalId, approval.processInstanceId())) {
      Instant now = clock.instant();
      ApprovalVerdict verdict = decision.verdict();
      List<ApprovalAction> existing = approvals.actions(approvalId);
      List<ApprovalAction> mine = existing.stream().filter(a -> a.subject().equals(approver.principalId())).toList();

      // Who is asking comes first: someone who holds none of the case's approver groups learns nothing about its state.
      List<ApprovalCase.Requirement> scope = decision.requirementId() == null ? approval.requirements()
          : approval.requirements().stream().filter(r -> r.requirementId().equals(decision.requirementId())).toList();
      if (scope.isEmpty()) {
        throw new ApprovalRuleException("UNKNOWN_REQUIREMENT", "Approval " + approvalId + " has no requirement " + decision.requirementId());
      }
      List<ApprovalCase.Requirement> inGroup = scope.stream().filter(r -> !ApprovalVotes.matchingGroups(r, approver.roles()).isEmpty()).toList();
      if (inGroup.isEmpty()) {
        throw new AccessDeniedException("None of your groups may decide on this approval");
      }

      // A retry of a decision already recorded: answered from what is stored, whatever the case became since.
      boolean explicitKey = decision.idempotencyKey() != null && !decision.idempotencyKey().isBlank();
      String key = explicitKey ? decision.idempotencyKey() : IMPLICIT_KEY + verdict.name();
      String payloadDigest = payloadDigest(decision);
      List<ApprovalAction> sameKey = mine.stream().filter(a -> a.idempotencyKey().equals(key)).toList();
      if (!sameKey.isEmpty()) {
        if (explicitKey && sameKey.stream().anyMatch(a -> !a.payloadDigest().equals(payloadDigest))) {
          throw new ApprovalRuleException("IDEMPOTENCY_CONFLICT", "Idempotency key " + key + " was already used on this approval with another decision");
        }
        return new Detail(approval, existing, request);
      }
      Optional<ApprovalAction> opposite = mine.stream().filter(a -> a.action() != verdict).findFirst();
      if (opposite.isPresent()) {
        throw new ApprovalRuleException("You already recorded " + opposite.get().action() + " on this approval");
      }
      if (approval.status() != ApprovalStatus.PENDING) {
        if (!mine.isEmpty()) return new Detail(approval, existing, request); // the same verdict again, after the case was resolved
        throw new ApprovalRuleException("Approval is " + approval.status());
      }
      if (!approval.deadlineAt().isAfter(now)) {
        throw new ApprovalRuleException("Approval expired at " + approval.deadlineAt());
      }
      if (decision.expectedTargetDigest() != null && !decision.expectedTargetDigest().equals(approval.targetDigest())) {
        throw new ApprovalRuleException("TARGET_MISMATCH", "Approval " + approvalId + " is bound to " + approval.targetDigest()
            + ", not to " + decision.expectedTargetDigest());
      }
      List<ApprovalCase.Requirement> votable = inGroup.stream().filter(r -> ApprovalVotes.mayVote(r, approver.principalId(), approval.requesterId())).toList();
      if (votable.isEmpty()) {
        throw new ApprovalRuleException("Separation of duties: the requester cannot approve their own request");
      }
      List<ApprovalCase.Requirement> fresh = votable.stream()
          .filter(r -> mine.stream().noneMatch(a -> a.requirementId().equals(r.requirementId()))).toList();
      if (fresh.isEmpty()) {
        return new Detail(approval, existing, request); // every requirement this principal may decide already has its vote
      }

      Task task = tasks.createTaskQuery().processInstanceBusinessKey(approval.businessKey()).taskDefinitionKey(ApprovalProcess.VERDICT_TASK).singleResult();
      if (task == null) {
        throw new IllegalStateException("Approval " + approval.id() + " has no open verdict task in process " + approval.processInstanceId()
            + "; an operator must inspect the workflow (dead-letter jobs) before it can be decided");
      }
      String comment = decision.comment();
      Map<String, Object> actor = new LinkedHashMap<>();
      actor.put("issuer", evidence.issuer());
      actor.put("subject", approver.principalId());
      String actorKey = evidence.issuer() + "|" + approver.principalId();
      for (ApprovalCase.Requirement requirement : fresh) {
        Map<String, Object> why = new LinkedHashMap<>();
        why.put("groups", ApprovalVotes.matchingGroups(requirement, approver.roles()));
        why.put("requesterMayApprove", requirement.requesterMayApprove());
        why.put("isRequester", approver.principalId().equals(approval.requesterId()));
        why.put("checkedAt", now.toString());
        approvals.insertAction(new ApprovalAction("apa-" + UUID.randomUUID(), approvalId, requirement.requirementId(), task.getId(), actor, actorKey,
            verdict, comment, key, payloadDigest, why, now));
      }
      List<ApprovalAction> all = approvals.actions(approvalId);
      boolean satisfied = verdict == ApprovalVerdict.APPROVE && ApprovalVotes.allSatisfied(approval, all);
      audit.record(approver.principalId(), "APPROVAL_DECISION", "approval_case", approvalId, request.id(),
          Map.of("verdict", verdict.name(), "comment", comment == null ? "" : comment,
              "requirements", fresh.stream().map(ApprovalCase.Requirement::requirementId).toList(), "requirementsSatisfied", satisfied));

      complete(task, ApprovalProcess.verdictVariables(verdict.name(), approver.principalId(), comment, satisfied));
      return new Detail(approvals.findById(approvalId).orElseThrow(), all, requests.findById(request.id()).orElseThrow());
    }
  }

  private String payloadDigest(Decision decision) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("action", decision.verdict().name());
    payload.put("requirementId", decision.requirementId());
    payload.put("expectedTargetDigest", decision.expectedTargetDigest());
    payload.put("comment", decision.comment());
    return Digests.sha256(json.write(payload));
  }

  private void complete(Task task, Map<String, Object> variables) {
    try {
      tasks.complete(task.getId(), new HashMap<>(variables));
    } catch (FlowableException e) {
      // Handlers rethrow their own exceptions unchanged; anything the engine wraps is surfaced once, with its cause.
      for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
        if (t instanceof ApprovalRuleException rule) throw rule;
        if (t instanceof IllegalStateException state) throw state;
      }
      throw e;
    }
  }

  // ---- cancelling ----

  /** The request ended by other means: every open case of the request is cancelled. Caller's transaction. */
  public void cancel(String requestId, String reason) {
    for (ApprovalCase a : approvals.findPendingByRequest(requestId)) cancelOne(a, reason, ApprovalStatus.CANCELLED);
  }

  /** The target of the open cases was replaced (a new plan attempt): they can no longer be decided. Caller's transaction. */
  public void supersede(String requestId, String reason) {
    for (ApprovalCase a : approvals.findPendingByRequest(requestId)) cancelOne(a, reason, ApprovalStatus.SUPERSEDED);
  }

  /**
   * The process receives the cancellation message and its cancel task resolves the case. A case whose process is not
   * waiting (never started, or stuck on a dead-lettered job) is resolved directly so nothing is abandoned.
   */
  private void cancelOne(ApprovalCase a, String reason, ApprovalStatus status) {
    if (a.processInstanceId() != null) {
      Execution waiting = runtime.createExecutionQuery().processInstanceId(a.processInstanceId())
          .messageEventSubscriptionName(ApprovalProcess.CANCEL_MESSAGE).singleResult();
      if (waiting != null) {
        Map<String, Object> variables = new HashMap<>();
        variables.put(ApprovalProcess.CANCELLATION_REASON, reason);
        variables.put(ApprovalProcess.CANCELLATION_STATUS, status.name());
        runtime.messageEventReceived(ApprovalProcess.CANCEL_MESSAGE, waiting.getId(), variables);
      } else {
        log.warn("Process {} of approval {} is not waiting for cancellation; resolving the approval directly", a.processInstanceId(), a.id());
      }
    }
    outcomes.cancelled(a.id(), reason, status); // no-op when the process already resolved it
  }

  public List<ApprovalAction> actions(String approvalId) {
    return new ArrayList<>(approvals.actions(approvalId));
  }
}
