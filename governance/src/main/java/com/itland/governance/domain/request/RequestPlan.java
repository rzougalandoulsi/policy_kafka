package com.itland.governance.domain.request;

import java.time.Instant;

/** One plan the Orchestrator proposed for a request. A replacement plan is a new attempt; contents never change. */
public record RequestPlan(
    String id,
    String requestId,
    int attemptNumber,
    String orchestratorScope,
    /** The Orchestrator's own plan id: opaque. */
    String externalPlanId,
    String planDigest,
    String manifestDigest,
    /** Opaque execution precondition as JSON; compared for equality only. */
    String stateToken,
    String planArtifactId,
    int contextContractVersion,
    Status status,
    Instant validUntil,
    Instant createdAt,
    Instant updatedAt,
    long revision) {

  public enum Status { PROPOSED, STALE, EXPIRED, SUPERSEDED, DISCARDED, DISPATCHED, EXECUTING, SUCCEEDED, PARTIALLY_FAILED, FAILED }
}
