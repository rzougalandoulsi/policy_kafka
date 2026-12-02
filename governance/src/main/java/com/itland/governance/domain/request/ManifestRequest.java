package com.itland.governance.domain.request;

import com.itland.governance.domain.manifest.Manifest;

import java.time.Instant;

public record ManifestRequest(
    String id,
    String principalId,
    String idempotencyKey,
    String teamId,
    String repositoryId,
    String environment,
    Manifest manifest,
    String manifestDigest,
    RequestStatus status,
    String planId,
    String planDigest,
    Long stateVersion,
    String failureReason,
    long version,
    Instant createdAt,
    Instant updatedAt,
    Instant completedAt,
    RequestMode mode,
    /** Git commit the client supplied as provenance; never proof of authorization. */
    String sourceCommit,
    /** Stable code behind the current status, for clients; null when the status needs no qualifier. */
    String statusReasonCode,
    /** request_plan.id of the attempt being evaluated or executed. */
    String currentPlanId) {

  public boolean dryRun() {
    return mode == RequestMode.DRY_RUN;
  }
}
