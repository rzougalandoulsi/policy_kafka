package com.itland.governance.api.approvals;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.itland.governance.application.approvals.workflow.ApprovalWorkflowService;
import com.itland.governance.domain.approval.ApprovalAction;
import com.itland.governance.domain.approval.ApprovalCase;
import com.itland.governance.domain.approval.ApprovalStatus;
import com.itland.governance.domain.approval.ApprovalVerdict;
import com.itland.governance.domain.approval.ApprovalVotes;
import com.itland.governance.api.Callers;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v1/approvals")
@Tag(name = "Approvals", description = "Approval cases: requirements returned by the policies, bound to one manifest or plan digest, decided per requirement")
public class ApprovalController {

  /**
   * A decision names an action and, optionally, the requirement it is about and the digest the approver reviewed.
   * Nothing else is accepted: no approver identity, no quorum figure, no workflow variable. {@code verdict} is the
   * earlier name of {@code action}.
   */
  public record DecisionBody(@NotNull @JsonAlias("verdict") ApprovalVerdict action, @Size(max = 200) String requirementId,
                             @Size(max = 200) String expectedTargetDigest, @Size(max = 2000) String comment) {}

  public record RequirementView(String requirementId, int requirementVersion, List<String> eligibleGroups, int quorum, boolean requesterMayApprove,
                                int expiresAfterSeconds, String message, List<String> findingKeys, int approvals, boolean satisfied) {}

  public record CaseView(String id, String requestId, String stage, int roundNumber, ApprovalStatus status, String planId, String targetDigest,
                         String manifestDigest, String planDigest, List<RequirementView> requirements, String requirementsDigest,
                         String openingEvaluationId, String policyReleaseId, String requesterId, Instant deadlineAt, Instant createdAt,
                         Instant completedAt, String resolutionReason, Instant evidenceExpiresAt, long revision, String processInstanceId) {}

  public record DecisionView(String id, String requirementId, String approverId, ApprovalVerdict verdict, String comment, Instant decidedAt) {}

  public record ApprovalDetail(CaseView approval, List<DecisionView> decisions, String requestStatus, String teamId, String repositoryId,
                               String environment) {}

  private final ApprovalWorkflowService approvals;
  private final Callers callers;

  public ApprovalController(ApprovalWorkflowService approvals, Callers callers) {
    this.approvals = approvals;
    this.callers = callers;
  }

  @GetMapping
  @Operation(summary = "List approval cases with the tally of each requirement", description = "Approvers/auditors see all; team members must pass teamId of one of their teams.")
  public Mono<List<CaseView>> list(Authentication auth, @RequestParam(required = false) ApprovalStatus status,
                                   @RequestParam(required = false) String teamId, @RequestParam(defaultValue = "100") int limit) {
    return approvals.list(callers.of(auth), status, teamId, limit).map(list -> list.stream().map(l -> view(l.approval(), l.actions())).toList());
  }

  @GetMapping("/{approvalId}")
  @Operation(summary = "Approval case: target, requirements with their tally, recorded votes, deadline")
  public Mono<ApprovalDetail> get(Authentication auth, @PathVariable String approvalId) {
    return approvals.get(callers.of(auth), approvalId).map(ApprovalController::detail);
  }

  @PostMapping("/{approvalId}/decisions")
  @Operation(summary = "Record an APPROVE or REJECT vote",
      description = "Idempotent: the same Idempotency-Key with the same body returns the recorded result; with another body it is a conflict. "
          + "Once every requirement has its quorum the case is APPROVED and the request is evaluated again with the approval evidence; "
          + "the request status changes when that evaluation completes.")
  public Mono<ApprovalDetail> decide(Authentication auth, @PathVariable String approvalId,
                                     @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                     @Valid @RequestBody DecisionBody body) {
    return approvals.decide(callers.of(auth), approvalId,
            new ApprovalWorkflowService.Decision(body.action(), body.requirementId(), body.expectedTargetDigest(), body.comment(), idempotencyKey))
        .map(ApprovalController::detail);
  }

  private static ApprovalDetail detail(ApprovalWorkflowService.Detail d) {
    return new ApprovalDetail(view(d.approval(), d.actions()),
        d.actions().stream().map(a -> new DecisionView(a.id(), a.requirementId(), a.subject(), a.action(), a.comment(), a.createdAt())).toList(),
        d.request().status().name(), d.request().teamId(), d.request().repositoryId(), d.request().environment());
  }

  private static CaseView view(ApprovalCase c, List<ApprovalAction> actions) {
    List<RequirementView> requirements = c.requirements().stream().map(r -> new RequirementView(r.requirementId(), r.requirementVersion(),
        r.eligibleGroups(), r.quorum(), r.requesterMayApprove(), r.expiresAfterSeconds(), r.message(), r.findingKeys(),
        ApprovalVotes.approvals(r, actions), ApprovalVotes.satisfied(r, actions))).toList();
    return new CaseView(c.id(), c.requestId(), c.stageName(), c.roundNumber(), c.status(), c.planId(), c.targetDigest(), c.manifestDigest(),
        c.planDigest(), requirements, c.requirementsDigest(), c.openingEvaluationId(), c.policyReleaseId(), c.requesterId(), c.deadlineAt(),
        c.createdAt(), c.completedAt(), c.resolutionReason(), c.evidenceExpiresAt(), c.revision(), c.processInstanceId());
  }
}
