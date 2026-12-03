package com.itland.governance.application.approvals.workflow;

import com.itland.governance.domain.approval.ApprovalStatus;
import com.itland.governance.infrastructure.observability.Mdc;
import org.flowable.engine.delegate.DelegateExecution;
import org.flowable.engine.delegate.JavaDelegate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The service tasks of the approval processes. Bean names are part of the BPMN contract and never change; the names
 * the first definitions used for the step after a quorum ({@code revalidateManifestDelegate},
 * {@code revalidatePlanDelegate}) are aliases of the approved handler, so an instance started on those definitions
 * ends the same way: the human outcome is recorded and the policy re-evaluation is left to durable work.
 */
@Configuration
public class ApprovalDelegates {

  @Bean(name = {"approvalApprovedDelegate", "revalidateManifestDelegate", "revalidatePlanDelegate"})
  JavaDelegate approvalApprovedDelegate(ApprovalOutcomes outcomes) {
    return execution -> {
      try (Mdc ignored = mdc(execution)) {
        outcomes.approved(ApprovalProcess.approvalId(execution), ApprovalProcess.string(execution, ApprovalProcess.APPROVER_ID));
        execution.setVariable(ApprovalProcess.REVALIDATION_RESULT, ApprovalProcess.RESULT_DEFERRED);
      }
    };
  }

  @Bean("rejectApprovalDelegate")
  JavaDelegate rejectApprovalDelegate(ApprovalOutcomes outcomes) {
    return execution -> {
      try (Mdc ignored = mdc(execution)) {
        if (ApprovalProcess.OUTCOME_REJECTED.equals(ApprovalProcess.string(execution, ApprovalProcess.OUTCOME))) {
          outcomes.rejected(ApprovalProcess.approvalId(execution), ApprovalProcess.string(execution, ApprovalProcess.APPROVER_ID),
              ApprovalProcess.string(execution, ApprovalProcess.DECISION_COMMENT));
        }
      }
    };
  }

  /** Deadline boundary timer (async executor thread, its own transaction). */
  @Bean("expireApprovalDelegate")
  JavaDelegate expireApprovalDelegate(ApprovalOutcomes outcomes) {
    return execution -> {
      try (Mdc ignored = mdc(execution)) {
        outcomes.expired(ApprovalProcess.approvalId(execution));
      }
    };
  }

  @Bean("cancelApprovalDelegate")
  JavaDelegate cancelApprovalDelegate(ApprovalOutcomes outcomes) {
    return execution -> {
      try (Mdc ignored = mdc(execution)) {
        String status = ApprovalProcess.string(execution, ApprovalProcess.CANCELLATION_STATUS);
        outcomes.cancelled(ApprovalProcess.approvalId(execution), ApprovalProcess.string(execution, ApprovalProcess.CANCELLATION_REASON),
            ApprovalStatus.SUPERSEDED.name().equals(status) ? ApprovalStatus.SUPERSEDED : ApprovalStatus.CANCELLED);
      }
    };
  }

  private static Mdc mdc(DelegateExecution execution) {
    return Mdc.of(ApprovalProcess.string(execution, ApprovalProcess.REQUEST_ID), ApprovalProcess.string(execution, ApprovalProcess.PLAN_ID),
        ApprovalProcess.approvalId(execution), execution.getProcessInstanceId());
  }
}
