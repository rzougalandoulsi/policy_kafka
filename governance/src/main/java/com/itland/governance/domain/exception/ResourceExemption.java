package com.itland.governance.domain.exception;

import java.time.Instant;
import java.util.List;

/**
 * The accepted, already existing non-compliance of one resource lifetime: the resource (team, type, canonical key and
 * incarnation) and one rule per exempted violation. It preserves or improves what exists; it never permits a new
 * resource, a recreated one or a worse value. No resource configuration is kept here, only the tolerated condition.
 */
public record ResourceExemption(
    String id,
    String teamId,
    String resourceType,
    String resourceKey,
    String incarnationId,
    String originalRepositoryId,
    /** ACTIVE, RETIRED or REVOKED. */
    String status,
    long revision,
    String evidenceReference,
    Instant createdAt,
    Instant retiredAt,
    Instant revokedAt,
    String revokeReason,
    List<Rule> rules) {

  /** One exempted violation of the resource. */
  public record Rule(
      String id,
      String resourceExemptionId,
      String policyId,
      String policySemanticsVersion,
      String constraintKey,
      String propertyPath,
      /** PRESERVE_EXACT, MAXIMUM_BOUND, MINIMUM_BOUND or PERMISSION_SUBSET; must be the strategy the policy declares. */
      String comparisonStrategy,
      /** The exact preserved value, or the bound that may only tighten. */
      Object toleratedCondition,
      /** ACTIVE, REMEDIATED, RETIRED or REVOKED. */
      String status,
      Instant validFrom,
      Instant expiresAt,
      long revision,
      Instant updatedAt) {}

  /** A rule of this exemption that a finding on this resource could use, with what the final OPA pass needs. */
  public record Candidate(ResourceExemption exemption, Rule rule) {}
}
