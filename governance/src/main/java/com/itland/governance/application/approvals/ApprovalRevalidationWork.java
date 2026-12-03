package com.itland.governance.application.approvals;

import com.itland.governance.application.evaluation.PolicyEvaluationService;
import com.itland.governance.application.lifecycle.ManifestEventHandler;
import com.itland.governance.application.submission.ManifestSubmissionService;
import com.itland.governance.application.work.WorkHandler;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.approval.ApprovalCase;
import com.itland.governance.domain.approval.ApprovalStatus;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.observability.Mdc;
import com.itland.governance.infrastructure.persistence.ApprovalRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;

/**
 * What follows an approved case, run from the work item committed with the last vote (data model 15.5). The policy
 * evaluation runs again on the same stored content, this time with the approval evidence, outside any transaction;
 * its outcome is applied in a short transaction afterwards. An approval is therefore never an authorization: a denial
 * that appeared meanwhile still denies, and a requirement the evidence does not satisfy opens another round. A
 * technical failure is retried; when the budget is spent the request fails and nothing is released.
 */
@Component
public class ApprovalRevalidationWork implements WorkHandler {

  private static final Duration EVALUATION_TIMEOUT = Duration.ofSeconds(30);

  private final ApprovalRepository approvals;
  private final ManifestRequestRepository requests;
  private final PolicyEvaluationService evaluation;
  private final ManifestSubmissionService submission;
  private final ManifestEventHandler plans;
  private final Blocking blocking;

  public ApprovalRevalidationWork(ApprovalRepository approvals, ManifestRequestRepository requests, PolicyEvaluationService evaluation,
                                  ManifestSubmissionService submission, ManifestEventHandler plans, Blocking blocking) {
    this.approvals = approvals;
    this.requests = requests;
    this.evaluation = evaluation;
    this.submission = submission;
    this.plans = plans;
    this.blocking = blocking;
  }

  @Override
  public WorkItem.Type type() {
    return WorkItem.Type.REVALIDATE_APPROVAL;
  }

  @Override
  public void handle(WorkItem item) {
    Optional<ApprovalCase> found = approvals.findById(String.valueOf(item.subject().get("approvalCaseId")));
    if (found.isEmpty() || found.get().status() != ApprovalStatus.APPROVED) return;
    ApprovalCase approval = found.get();
    String actor = String.valueOf(item.subject().getOrDefault("actor", "system"));
    try (Mdc ignored = Mdc.of(approval.requestId(), approval.planId(), approval.id(), approval.processInstanceId())) {
      GovernanceDecision decision = approval.stage() == GovernanceStage.REQUEST ? manifest(approval, actor) : plan(approval, actor);
      if (decision != null && decision.type() == DecisionType.ERROR) {
        throw com.itland.governance.application.evaluation.EvaluationErrors.workFailure(decision);
      }
    } catch (ManifestEventHandler.RetryableException e) {
      throw new RetryableWorkException("CONCURRENT_CHANGE", e.getMessage());
    }
  }

  private GovernanceDecision manifest(ApprovalCase approval, String actor) {
    ManifestRequest request = requests.findById(approval.requestId()).orElseThrow();
    if (request.status() != RequestStatus.PENDING_APPROVAL_STAGE1) return null;
    if (!approval.manifestDigest().equals(request.manifestDigest())) {
      throw new IllegalStateException("Approval " + approval.id() + " does not refer to the stored manifest");
    }
    GovernanceDecision decision = evaluation.evaluate(GovernanceStage.REQUEST, request, Set.of(), null).block(EVALUATION_TIMEOUT);
    if (decision == null) throw new IllegalStateException("Re-evaluation of request " + request.id() + " produced no decision");
    boolean applied = blocking.transactional(() -> submission.applyAfterApproval(request.id(), approval.id(), decision, actor));
    if (!applied) throw new RetryableWorkException("CONCURRENT_CHANGE", "A grant changed during the re-evaluation of request " + request.id());
    return decision;
  }

  private GovernanceDecision plan(ApprovalCase approval, String actor) {
    ManifestEventHandler.PlanStep step = blocking.transactional(() -> plans.prepareRevalidation(approval, actor));
    if (!step.needsEvaluation()) return null;
    GovernanceDecision decision = plans.evaluatePlan(step);
    blocking.transactionalVoid(() -> plans.completePlan(step, decision));
    return decision;
  }

  @Override
  public void exhausted(WorkItem item, String code, String error) {
    approvals.findById(String.valueOf(item.subject().get("approvalCaseId"))).ifPresent(approval -> {
      if (approval.stage() == GovernanceStage.REQUEST) {
        submission.revalidationExhausted(approval.requestId(), approval.id(), code, error);
      } else {
        blocking.transactionalVoid(() -> plans.revalidationExhausted(approval, code, error));
      }
    });
  }
}
