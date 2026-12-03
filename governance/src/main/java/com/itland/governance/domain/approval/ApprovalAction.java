package com.itland.governance.domain.approval;

import java.time.Instant;
import java.util.Map;

/** One authenticated vote on one requirement of a case. Never updated: it is evidence. */
public record ApprovalAction(
    String id,
    String caseId,
    String requirementId,
    String taskId,
    /** Issuer and subject of the principal as authenticated. */
    Map<String, Object> actorRef,
    /** Canonical identity the quorum counts once. */
    String actorKey,
    ApprovalVerdict action,
    String comment,
    String idempotencyKey,
    String payloadDigest,
    /** Why the actor was eligible when the vote was recorded (matching groups, separation of duties). */
    Map<String, Object> authorizationEvidence,
    Instant createdAt) {

  public String subject() {
    Object subject = actorRef == null ? null : actorRef.get("subject");
    return subject == null ? actorKey : subject.toString();
  }
}
