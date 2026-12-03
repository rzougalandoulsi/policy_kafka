package com.itland.governance.domain.request;

import java.util.Set;

public enum RequestStatus {
  RECEIVED,
  STAGE1_DENIED,
  PENDING_APPROVAL_STAGE1,
  SUBMITTED,
  PLAN_PROPOSED,
  PENDING_APPROVAL_STAGE2,
  PLAN_AUTHORIZED,
  /** The backend confirmed that it started executing the authorized plan. */
  EXECUTING,
  /** An execution command was dispatched and its outcome is not known; the team slot is kept until the backend answers. */
  RECOVERY_REQUIRED,
  PLAN_REJECTED,
  EVALUATION_ERROR,
  APPROVAL_EXPIRED,
  STALE_PLAN,
  REJECTED_BY_ORCHESTRATOR,
  COMPLETED,
  FAILED,
  /** Dry run: the plan and the policy report are complete; nothing was executed and no approval was opened. */
  DRY_RUN_COMPLETED,
  /** Cancelled before any execution command was issued. */
  CANCELLED;

  private static final Set<RequestStatus> TERMINAL = Set.of(
      STAGE1_DENIED, PLAN_REJECTED, APPROVAL_EXPIRED, STALE_PLAN, REJECTED_BY_ORCHESTRATOR, COMPLETED, FAILED, DRY_RUN_COMPLETED, CANCELLED);

  public boolean terminal() {
    return TERMINAL.contains(this);
  }
}
