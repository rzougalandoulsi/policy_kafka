package com.itland.governance.domain.request;

import java.time.Instant;

/** Immutable evidence of one request: what was submitted, what was planned, what was evaluated. Never a current-state view. */
public record RequestArtifact(
    String id,
    String requestId,
    Type type,
    String schemaName,
    int schemaVersion,
    int canonicalizationVersion,
    String contentDigest,
    long byteSize,
    /** JSON text; null once the content was purged (digest, type and size remain). */
    String payload,
    Instant createdAt,
    Instant purgedAt) {

  public enum Type { SUBMISSION, PLAN, EVALUATION_CONTEXT, DETECTION_RESULT, FINAL_RESULT, APPROVAL_EVIDENCE, EXECUTION_RESULT }
}
