package com.itland.governance.application.approvals.workflow;

import com.itland.governance.application.approvals.ApprovalEvidenceService;
import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.usage.QuotaReservationService;
import com.itland.governance.domain.approval.ApprovalCase;
import com.itland.governance.domain.approval.ApprovalStatus;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestLifecycle;
import com.itland.governance.domain.request.RequestPlan;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.kafka.ManifestCommandPublisher;
import com.itland.governance.infrastructure.observability.GovernanceMetrics;
import com.itland.governance.infrastructure.persistence.ApprovalRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.RequestPlanRepository;
import com.itland.governance.infrastructure.persistence.WorkItemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What each end of an approval process does, in the transaction of the engine step that reached it (a verdict, the
 * deadline timer, a cancellation). These handlers are the only writers of the case status. Every one of them takes
 * the case row lock first and leaves a case that is no longer PENDING alone, so of a final vote, the deadline and a
 * cancellation racing each other exactly one has an effect.
 *
 * <p>An approval authorizes nothing by itself: {@link #approved} stores the evidence and schedules the policy
 * re-evaluation as durable work, in the same transaction as the vote, and returns.
 */
@Component
public class ApprovalOutcomes {

  private static final Logger log = LoggerFactory.getLogger(ApprovalOutcomes.class);

  private final ApprovalRepository approvals;
  private final ManifestRequestRepository requests;
  private final RequestPlanRepository requestPlans;
  private final ApprovalEvidenceService evidence;
  private final WorkItemRepository work;
  private final ManifestCommandPublisher publisher;
  private final QuotaReservationService reservations;
  private final AuditService audit;
  private final GovernanceMetrics metrics;
  private final Clock clock;

  public ApprovalOutcomes(ApprovalRepository approvals, ManifestRequestRepository requests, RequestPlanRepository requestPlans,
                          ApprovalEvidenceService evidence, WorkItemRepository work, ManifestCommandPublisher publisher,
                          QuotaReservationService reservations, AuditService audit, GovernanceMetrics metrics, Clock clock) {
    this.approvals = approvals;
    this.requests = requests;
    this.requestPlans = requestPlans;
    this.evidence = evidence;
    this.work = work;
    this.publisher = publisher;
    this.reservations = reservations;
    this.audit = audit;
    this.metrics = metrics;
    this.clock = clock;
  }

  public static String revalidationKey(String approvalId) {
    return "REVALIDATE_APPROVAL:" + approvalId;
  }

  /** Every requirement has its quorum: evidence artifact, then the re-evaluation as durable work. Nothing is released here. */
  public void approved(String approvalId, String actor) {
    ApprovalCase approval = pending(approvalId);
    if (approval == null) return;
    Instant now = clock.instant();
    resolve(approval, ApprovalStatus.APPROVED, "Requirements satisfied");
    String artifactId = evidence.record(approval, approvals.actions(approvalId), now);
    Map<String, Object> subject = new LinkedHashMap<>();
    subject.put("approvalCaseId", approvalId);
    subject.put("actor", actor == null ? "system" : actor);
    work.enqueue(revalidationKey(approvalId), approval.requestId(), WorkItem.Type.REVALIDATE_APPROVAL, subject, now);
    Map<String, Object> details = details(approval);
    details.put("evidenceArtifactId", artifactId);
    audit.record(actor == null ? "system" : actor, "APPROVAL_APPROVED", "approval_case", approvalId, approval.requestId(), details);
  }

  /** A REJECT vote: the request is denied (stage 1) or its plan rejected (stage 2, REJECT_PLAN APPROVAL_REJECTED). */
  public void rejected(String approvalId, String actor, String comment) {
    ApprovalCase approval = pending(approvalId);
    if (approval == null) return;
    resolve(approval, ApprovalStatus.REJECTED, "Rejected by " + actor);
    ManifestRequest request = requests.findById(approval.requestId()).orElseThrow();
    RequestStatus target = approval.stage() == GovernanceStage.REQUEST ? RequestStatus.STAGE1_DENIED : RequestStatus.PLAN_REJECTED;
    String reason = "Rejected by approver " + actor + (comment == null || comment.isBlank() ? "" : ": " + comment);
    String outboxId = close(approval, request, target, reason, "APPROVAL_REJECTED");
    Map<String, Object> details = details(approval);
    if (outboxId != null) details.put("outboxId", outboxId);
    audit.record(actor, "APPROVAL_REJECTED_RELEASE", "manifest_request", request.id(), request.id(), details);
  }

  /** The deadline passed: APPROVAL_EXPIRED, REJECT_PLAN for stage 2, reservations released. */
  public void expired(String approvalId) {
    ApprovalCase approval = pending(approvalId);
    if (approval == null) {
      log.info("Deadline of approval {} fired after it was resolved; nothing to do", approvalId);
      return;
    }
    resolve(approval, ApprovalStatus.EXPIRED, "Expired at " + approval.deadlineAt());
    ManifestRequest request = requests.findById(approval.requestId()).orElseThrow();
    String outboxId = close(approval, request, RequestStatus.APPROVAL_EXPIRED, "Approval " + approvalId + " expired", "APPROVAL_EXPIRED");
    reservations.release(request.id(), "APPROVAL_EXPIRED");
    Map<String, Object> details = details(approval);
    if (outboxId != null) details.put("outboxId", outboxId);
    audit.record("system", "APPROVAL_EXPIRED", "approval_case", approvalId, approval.requestId(), details);
  }

  /** The request ended or its plan was replaced while the case was open; nothing is published. */
  public void cancelled(String approvalId, String reason, ApprovalStatus status) {
    ApprovalCase approval = pending(approvalId);
    if (approval == null) return;
    resolve(approval, status, reason == null ? "Request ended" : reason);
    Map<String, Object> details = details(approval);
    details.put("reason", reason == null ? "" : reason);
    audit.record("system", status == ApprovalStatus.SUPERSEDED ? "APPROVAL_SUPERSEDED" : "APPROVAL_CANCELLED", "approval_case", approvalId,
        approval.requestId(), details);
  }

  private ApprovalCase pending(String approvalId) {
    ApprovalCase approval = approvals.lockById(approvalId).orElseThrow(() -> new IllegalStateException("Approval " + approvalId + " vanished"));
    return approval.status() == ApprovalStatus.PENDING ? approval : null;
  }

  private void resolve(ApprovalCase approval, ApprovalStatus status, String reason) {
    if (!approvals.resolve(approval.id(), approval.revision(), status, reason, clock.instant())) {
      throw new IllegalStateException("Concurrent modification of approval " + approval.id());
    }
    metrics.recordApprovalResolved(approval.stageName(), status.name());
    log.info("Approval {} for request {} resolved as {} ({})", approval.id(), approval.requestId(), status, reason);
  }

  /** Ends the request when it is still waiting on this case; for a plan, tells the Orchestrator to drop it. */
  private String close(ApprovalCase approval, ManifestRequest request, RequestStatus target, String reason, String reasonCode) {
    if (!RequestLifecycle.canTransition(request.status(), target)) return null;
    if (!requests.transition(request.id(), request.version(), request.status(), target, reason, null, null, null, null, clock.instant())) {
      throw new IllegalStateException("Concurrent modification of request " + request.id());
    }
    log.info("Request {} {} -> {} ({})", request.id(), request.status(), target, reason);
    if (approval.stage() != GovernanceStage.ACTION_PLAN) return null;
    requestPlans.mark(approval.planId(), RequestPlan.Status.DISCARDED, clock.instant());
    return publisher.enqueueReject(request, approval.planId(), approval.planDigest(), approval.openingEvaluationId(), reasonCode, List.of());
  }

  private static Map<String, Object> details(ApprovalCase approval) {
    Map<String, Object> d = new LinkedHashMap<>();
    d.put("approvalId", approval.id());
    d.put("stage", approval.stageName());
    d.put("round", approval.roundNumber());
    d.put("targetDigest", approval.targetDigest());
    if (approval.planId() != null) d.put("planId", approval.planId());
    if (approval.processInstanceId() != null) d.put("processInstanceId", approval.processInstanceId());
    return d;
  }
}
