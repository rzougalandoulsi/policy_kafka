package com.itland.governance.domain.execution;

import java.time.Instant;

/** The apply slot of a team: who holds it and under which generation. */
public record TeamExecutionSlot(String teamId, String ownerRequestId, String ownerPlanId, long fencingToken, State state, Instant acquiredAt,
                                Instant updatedAt, long revision) {

  public enum State { IDLE, HELD, RECOVERY_REQUIRED }

  /** A request that found the slot taken; {@code purpose} says what to resume when it is handed the slot. */
  public record Waiter(String requestId, String teamId, Purpose purpose, java.util.Map<String, Object> subject, Instant enqueuedAt) {}

  public enum Purpose { PLAN, REVALIDATE }

  public boolean ownedBy(String requestId) {
    return state != State.IDLE && requestId.equals(ownerRequestId);
  }
}
