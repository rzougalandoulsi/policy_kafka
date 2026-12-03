package com.itland.governance.domain.request;

import java.util.Map;
import java.util.Set;

import static com.itland.governance.domain.request.RequestStatus.*;

/** Legal state transitions. Anything not listed here is rejected and recorded as out-of-order. */
public final class RequestLifecycle {

  private static final Map<RequestStatus, Set<RequestStatus>> ALLOWED = Map.ofEntries(
      Map.entry(RECEIVED, Set.of(STAGE1_DENIED, PENDING_APPROVAL_STAGE1, SUBMITTED, EVALUATION_ERROR, DRY_RUN_COMPLETED, CANCELLED)),
      Map.entry(EVALUATION_ERROR, Set.of(STAGE1_DENIED, PENDING_APPROVAL_STAGE1, SUBMITTED, PLAN_AUTHORIZED, PLAN_REJECTED, PENDING_APPROVAL_STAGE2, PLAN_PROPOSED, DRY_RUN_COMPLETED, CANCELLED, FAILED)),
      // FAILED from an approval wait: the re-evaluation after the approval could not be obtained within its retry budget.
      Map.entry(PENDING_APPROVAL_STAGE1, Set.of(SUBMITTED, STAGE1_DENIED, APPROVAL_EXPIRED, CANCELLED, FAILED)),
      Map.entry(SUBMITTED, Set.of(PLAN_PROPOSED, PLAN_REJECTED, REJECTED_BY_ORCHESTRATOR, CANCELLED)),
      // PLAN_PROPOSED -> SUBMITTED: the plan's validity passed before it could be authorized; a new one is requested.
      Map.entry(PLAN_PROPOSED, Set.of(PLAN_AUTHORIZED, PLAN_REJECTED, PENDING_APPROVAL_STAGE2, EVALUATION_ERROR, REJECTED_BY_ORCHESTRATOR, DRY_RUN_COMPLETED, CANCELLED, FAILED, SUBMITTED, STALE_PLAN)),
      // PENDING_APPROVAL_STAGE2 -> SUBMITTED is replanning: the approved plan went stale before it could be authorized.
      Map.entry(PENDING_APPROVAL_STAGE2, Set.of(PLAN_AUTHORIZED, PLAN_REJECTED, APPROVAL_EXPIRED, STALE_PLAN, REJECTED_BY_ORCHESTRATOR, CANCELLED, FAILED, SUBMITTED)),
      // PLAN_AUTHORIZED -> SUBMITTED is replanning: the Orchestrator refused the authorized plan as stale before any dispatch.
      Map.entry(PLAN_AUTHORIZED, Set.of(EXECUTING, RECOVERY_REQUIRED, COMPLETED, FAILED, STALE_PLAN, REJECTED_BY_ORCHESTRATOR, SUBMITTED)),
      // Once the backend started, only its confirmed outcome ends the request; nothing here can cancel or replan it.
      Map.entry(EXECUTING, Set.of(COMPLETED, FAILED, RECOVERY_REQUIRED)),
      // Recovery ends with what the backend reports: an outcome, a running execution, or a command it never accepted.
      Map.entry(RECOVERY_REQUIRED, Set.of(COMPLETED, FAILED, EXECUTING, STALE_PLAN, REJECTED_BY_ORCHESTRATOR)),
      Map.entry(STAGE1_DENIED, Set.of()),
      Map.entry(PLAN_REJECTED, Set.of()),
      Map.entry(APPROVAL_EXPIRED, Set.of()),
      Map.entry(STALE_PLAN, Set.of()),
      Map.entry(REJECTED_BY_ORCHESTRATOR, Set.of()),
      Map.entry(COMPLETED, Set.of()),
      Map.entry(FAILED, Set.of()),
      Map.entry(DRY_RUN_COMPLETED, Set.of()),
      Map.entry(CANCELLED, Set.of()));

  private RequestLifecycle() {}

  /**
   * A team registration has no manifest stages and no plan: it is sent to the Orchestrator and ends with its answer.
   * Kept apart from the manifest transitions so that an execution outcome can never end a manifest request that has
   * no authorized plan.
   */
  private static final Map<RequestStatus, Set<RequestStatus>> REGISTRATION = Map.of(
      RECEIVED, Set.of(SUBMITTED),
      SUBMITTED, Set.of(COMPLETED, FAILED));

  public static boolean canTransitionRegistration(RequestStatus from, RequestStatus to) {
    return REGISTRATION.getOrDefault(from, Set.of()).contains(to);
  }


  public static boolean canTransition(RequestStatus from, RequestStatus to) {
    return ALLOWED.getOrDefault(from, Set.of()).contains(to);
  }

  public static RequestStatus transition(RequestStatus from, RequestStatus to) {
    if (!canTransition(from, to)) {
      throw new IllegalTransitionException(from, to);
    }
    return to;
  }

  public static class IllegalTransitionException extends RuntimeException {
    public IllegalTransitionException(RequestStatus from, RequestStatus to) {
      super("Illegal request transition " + from + " -> " + to);
    }
  }
}
