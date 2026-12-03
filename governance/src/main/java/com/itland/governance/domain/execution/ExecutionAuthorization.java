package com.itland.governance.domain.execution;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Governance's permission to execute one exact plan: the final ALLOW evaluation it rests on, the plan digest, the
 * state precondition, the approval cases used, the team slot generation and the window in which the backend may
 * accept the command. The command id never changes: a publication retry sends the same command again.
 */
public record ExecutionAuthorization(
    String id,
    String requestId,
    String planId,
    String evaluationId,
    String planDigest,
    Map<String, Object> stateToken,
    List<String> approvalCaseIds,
    String teamId,
    long teamFencingToken,
    Instant issuedAt,
    Instant expiresAt,
    Status status,
    String commandId,
    String outboxId,
    Instant lastStatusQueryAt,
    Instant updatedAt,
    long revision) {

  public enum Status {
    ISSUED, PUBLISHED, ACKNOWLEDGED, COMPLETED, INVALIDATED, EXPIRED, OUTCOME_UNKNOWN;

    /** The backend may still act on the command, or its outcome is not known. */
    public boolean live() {
      return this == ISSUED || this == PUBLISHED || this == ACKNOWLEDGED || this == OUTCOME_UNKNOWN;
    }
  }
}
