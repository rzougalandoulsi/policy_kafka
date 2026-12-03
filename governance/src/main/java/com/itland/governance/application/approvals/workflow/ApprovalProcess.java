package com.itland.governance.application.approvals.workflow;

import com.itland.governance.domain.approval.ApprovalCase;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.request.ManifestRequest;
import org.flowable.engine.delegate.DelegateExecution;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The contract between Governance and the BPMN definitions under {@code classpath:/processes}: definition keys, the
 * verdict task, the cancellation message and the process variables. Variables are small immutable identifiers and
 * primitives only (never a manifest, an action list or the requirements); their names are append-only across BPMN
 * versions, and the variables the first definitions read are still set so instances started on them can finish.
 */
public final class ApprovalProcess {

  public static final String MANIFEST_APPROVAL = "governance-manifest-approval";
  public static final String ACTION_PLAN_APPROVAL = "governance-action-plan-approval";
  public static final String APPROVAL_DECISION = "governance-approval-decision";
  public static final List<String> DEFINITION_KEYS = List.of(MANIFEST_APPROVAL, ACTION_PLAN_APPROVAL, APPROVAL_DECISION);

  public static final String VERDICT_TASK = "collectVerdict";
  public static final String CANCEL_MESSAGE = "approvalCancelled";

  public static final String APPROVAL_ID = "approvalId";
  public static final String REQUEST_ID = "requestId";
  public static final String TEAM_ID = "teamId";
  public static final String REPOSITORY_ID = "repositoryId";
  public static final String ENVIRONMENT = "environment";
  public static final String STAGE = "governanceStage";
  public static final String DECISION_ID = "decisionId";
  public static final String POLICY_REVISION = "policyRevision";
  public static final String DIGEST = "digest";
  public static final String PLAN_ID = "planId";
  public static final String PLAN_DIGEST = "planDigest";
  public static final String REQUIREMENTS_DIGEST = "requirementsDigest";
  /** Candidate groups of the verdict task: every group that may vote on at least one requirement of the case. */
  public static final String APPROVER_ROLES = "approverRoles";
  public static final String REQUESTER_ID = "requesterId";
  public static final String DEADLINE = "approvalDeadline";
  /** Set by Governance when it completes the verdict task: every requirement of the case has its quorum. */
  public static final String REQUIREMENTS_SATISFIED = "requirementsSatisfied";
  // Read by the first definitions only (quorum gateway, shadow switch); kept so their instances can finish.
  public static final String REQUIRED_APPROVALS = "requiredApprovals";
  public static final String APPROVED_COUNT = "approvedCount";
  public static final String SEPARATION_OF_DUTIES = "separationOfDuties";
  public static final String AUTHORITATIVE = "authoritative";
  public static final String REVALIDATION_RESULT = "revalidationResult";
  // Set when the verdict task is completed.
  public static final String VERDICT = "verdict";
  public static final String APPROVER_ID = "approverId";
  public static final String DECISION_COMMENT = "decisionComment";
  // Set by the shared sub-process and by a cancellation.
  public static final String OUTCOME = "approvalOutcome";
  public static final String CANCELLATION_REASON = "cancellationReason";
  public static final String CANCELLATION_STATUS = "cancellationStatus";

  public static final String OUTCOME_APPROVED = "APPROVED";
  public static final String OUTCOME_REJECTED = "REJECTED";
  /** The policy re-evaluation after an approval runs later, from durable work; the process only records the human outcome. */
  public static final String RESULT_DEFERRED = "DEFERRED";

  private ApprovalProcess() {}

  public static String definitionKey(GovernanceStage stage) {
    return stage == GovernanceStage.REQUEST ? MANIFEST_APPROVAL : ACTION_PLAN_APPROVAL;
  }

  public static Map<String, Object> startVariables(ApprovalCase approval, ManifestRequest request) {
    TreeSet<String> groups = new TreeSet<>();
    approval.requirements().forEach(r -> groups.addAll(r.eligibleGroups()));
    Map<String, Object> v = new HashMap<>();
    v.put(APPROVAL_ID, approval.id());
    v.put(REQUEST_ID, request.id());
    v.put(TEAM_ID, request.teamId());
    v.put(REPOSITORY_ID, request.repositoryId());
    v.put(ENVIRONMENT, request.environment());
    v.put(STAGE, approval.stage().name());
    v.put(DECISION_ID, approval.openingEvaluationId());
    v.put(POLICY_REVISION, approval.policyReleaseId());
    v.put(DIGEST, approval.targetDigest());
    v.put(PLAN_ID, approval.planId());
    v.put(PLAN_DIGEST, approval.planDigest());
    v.put(REQUIREMENTS_DIGEST, approval.requirementsDigest());
    v.put(APPROVER_ROLES, String.join(",", groups));
    v.put(REQUESTER_ID, approval.requesterId());
    v.put(DEADLINE, Date.from(approval.deadlineAt()));
    v.put(REQUIREMENTS_SATISFIED, false);
    v.put(REQUIRED_APPROVALS, 1);
    v.put(APPROVED_COUNT, 0);
    v.put(SEPARATION_OF_DUTIES, approval.requirements().stream().noneMatch(ApprovalCase.Requirement::requesterMayApprove));
    v.put(AUTHORITATIVE, true);
    return v;
  }

  /** What Governance sets when it completes the verdict task, for the current and for the first quorum gateway. */
  public static Map<String, Object> verdictVariables(String verdict, String approverId, String comment, boolean requirementsSatisfied) {
    Map<String, Object> v = new HashMap<>();
    v.put(VERDICT, verdict);
    v.put(APPROVER_ID, approverId);
    v.put(DECISION_COMMENT, comment == null ? "" : comment);
    v.put(REQUIREMENTS_SATISFIED, requirementsSatisfied);
    v.put(APPROVED_COUNT, requirementsSatisfied ? Integer.MAX_VALUE : 0);
    return v;
  }

  // ---- typed access from delegates ----

  public static String approvalId(DelegateExecution execution) {
    return string(execution, APPROVAL_ID);
  }

  public static String string(DelegateExecution execution, String name) {
    Object v = execution.getVariable(name);
    return v == null ? null : v.toString();
  }
}
