package com.itland.governance.domain.request;

/**
 * The client-facing status model of the target architecture, derived from the internal status. The internal state
 * machine is replaced by this model in a later step (ADR 0012); until then `/api/v2` reads through this projection
 * and `/api/v1` keeps the internal names.
 */
public record RequestProjection(Status status, String reasonCode) {

  public enum Status {
    RECEIVED, VALIDATING_MANIFEST, WAITING_FOR_CONTEXT, WAITING_FOR_PLAN, VALIDATING_PLAN, PENDING_APPROVAL, READY_FOR_EXECUTION,
    EXECUTING, COMPLETED, DRY_RUN_COMPLETED, REJECTED, FAILED, RECOVERY_REQUIRED, CANCELLED, EXPIRED;

    public boolean terminal() {
      return switch (this) {
        case COMPLETED, DRY_RUN_COMPLETED, REJECTED, FAILED, CANCELLED, EXPIRED -> true;
        default -> false;
      };
    }
  }

  public static RequestProjection of(ManifestRequest r) {
    return of(r.status(), r.planId(), r.statusReasonCode());
  }

  /** Internal statuses shown as {@code target}. EVALUATION_ERROR is left out: it depends on whether a plan exists. */
  public static java.util.Set<RequestStatus> internalOf(Status target) {
    java.util.Set<RequestStatus> out = java.util.EnumSet.noneOf(RequestStatus.class);
    for (RequestStatus s : RequestStatus.values()) {
      if (s != RequestStatus.EVALUATION_ERROR && of(s, null, null).status() == target) out.add(s);
    }
    return out;
  }

  public static RequestProjection of(RequestStatus status, String planId, String stored) {
    return switch (status) {
      case RECEIVED -> new RequestProjection(Status.RECEIVED, stored);
      // A failed evaluation is retried; it is a qualifier of the stage being validated, not a status of its own.
      case EVALUATION_ERROR -> new RequestProjection(planId == null ? Status.VALIDATING_MANIFEST : Status.VALIDATING_PLAN, or(stored, "POLICY_EVALUATION_RETRY"));
      case STAGE1_DENIED -> new RequestProjection(Status.REJECTED, or(stored, "POLICY_DENIED_MANIFEST"));
      case PENDING_APPROVAL_STAGE1 -> new RequestProjection(Status.PENDING_APPROVAL, or(stored, "MANIFEST_APPROVAL_REQUIRED"));
      case SUBMITTED -> new RequestProjection(Status.WAITING_FOR_PLAN, stored);
      // While the evaluation is being retried the stored code says so (POLICY_EVALUATION_RETRY).
      case PLAN_PROPOSED -> new RequestProjection(Status.VALIDATING_PLAN, stored);
      case PENDING_APPROVAL_STAGE2 -> new RequestProjection(Status.PENDING_APPROVAL, or(stored, "PLAN_APPROVAL_REQUIRED"));
      case PLAN_AUTHORIZED -> new RequestProjection(Status.READY_FOR_EXECUTION, stored);
      case EXECUTING -> new RequestProjection(Status.EXECUTING, stored);
      case RECOVERY_REQUIRED -> new RequestProjection(Status.RECOVERY_REQUIRED, or(stored, "EXECUTION_OUTCOME_UNKNOWN"));
      case PLAN_REJECTED -> new RequestProjection(Status.REJECTED, or(stored, "POLICY_DENIED_PLAN"));
      case APPROVAL_EXPIRED -> new RequestProjection(Status.EXPIRED, or(stored, "APPROVAL_EXPIRED"));
      // Reached once the plan attempts are used up, or when the plan went stale while it waited for an approval.
      case STALE_PLAN -> new RequestProjection(Status.FAILED, or(stored, "PLAN_STALE"));
      case REJECTED_BY_ORCHESTRATOR -> new RequestProjection(Status.FAILED, or(stored, "BACKEND_REJECTED"));
      case COMPLETED -> new RequestProjection(Status.COMPLETED, stored);
      case FAILED -> new RequestProjection(Status.FAILED, or(stored, "EXECUTION_FAILED"));
      case DRY_RUN_COMPLETED -> new RequestProjection(Status.DRY_RUN_COMPLETED, stored);
      case CANCELLED -> new RequestProjection(Status.CANCELLED, stored);
    };
  }

  private static String or(String stored, String fallback) {
    return stored == null ? fallback : stored;
  }
}
