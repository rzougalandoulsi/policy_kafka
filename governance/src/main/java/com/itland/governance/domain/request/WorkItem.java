package com.itland.governance.domain.request;

import java.time.Instant;
import java.util.Map;

/** One unit of durable, retryable application work. */
public record WorkItem(
    String id,
    String deduplicationKey,
    String requestId,
    Type type,
    Map<String, Object> subject,
    Status status,
    Instant availableAt,
    int attemptCount,
    String lastErrorCode,
    Instant createdAt) {

  public enum Type { EVALUATE_MANIFEST, PROCESS_PLAN, APPLY_RESULT, REVALIDATE_APPROVAL, RECOVER_EXECUTION, RECONCILE_EXEMPTIONS }

  public enum Status { READY, RUNNING, RETRY, DONE, BLOCKED }
}
